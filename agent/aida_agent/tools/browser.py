"""浏览器工具（Playwright，M2 §5）。

设计要点：

1. **登录态落用户数据目录**，不落数据库。用 ``launch_persistent_context`` 打开一个
   固定的 profile 目录（默认 ``<data_dir>/browser``），cookie/localStorage 都由
   Chromium 自己管；我们既不读也不写 cookie，更不会把它塞进 ``tool_call.output``。
2. **浏览器句柄不进图 state**（SPEC §3.3 硬约束）：实例挂在模块级单例上，
   ``interrupt()``/resume 重放节点时不会试图序列化一个 Playwright 对象。
3. **首次使用才下载 Chromium**：不 import 就不装。缺依赖时返回可执行的修复命令，
   而不是抛异常把整轮打挂。
4. 截图落 ``<data_dir>/screenshots``，回给模型的是路径（模型能继续用 read_file 看）。

工具与级别（Java 侧 ``ToolPolicy`` 同步登记）：
open/goto/screenshot/extract/close = ALLOW（读为主）；
click/fill = CONFIRM（可能触发提交、下单、发消息，必须让人看一眼）。
"""

from __future__ import annotations

import asyncio
import logging
from pathlib import Path
from typing import Any

from .. import config
from ..ids import ulid
from .result import ERR_EXEC_FAILED, ERR_TIMEOUT, ERR_UNSUPPORTED, ToolResult

logger = logging.getLogger(__name__)

_state: dict[str, Any] = {"playwright": None, "context": None, "page": None}
_lock = asyncio.Lock()


def _profile_dir() -> Path:
    raw = (config.settings.browser_profile_dir or "").strip()
    base = Path(raw).expanduser() if raw else _data_root() / "browser"
    if not base.is_absolute():
        base = Path.cwd() / base
    base.mkdir(parents=True, exist_ok=True)
    return base


def _data_root() -> Path:
    path = Path(config.settings.data_dir).expanduser()
    if not path.is_absolute():
        path = Path.cwd() / path
    path.mkdir(parents=True, exist_ok=True)
    return path


def _screenshot_dir() -> Path:
    path = _data_root() / "screenshots"
    path.mkdir(parents=True, exist_ok=True)
    return path


def _check_enabled() -> ToolResult | None:
    if not config.settings.browser_enabled:
        return ToolResult.failure(ERR_UNSUPPORTED, "浏览器工具已被配置关闭（AIDA_AGENT_BROWSER_ENABLED=false）。")
    return None


async def _ensure_page() -> Any:
    """拿到（必要时创建）页面。调用方必须已持有 ``_lock``。"""
    from playwright.async_api import async_playwright  # 延迟导入：没装也不影响其它工具

    if _state["page"] is not None and not _state["page"].is_closed():
        return _state["page"]

    if _state["playwright"] is None:
        _state["playwright"] = await async_playwright().start()
    if _state["context"] is None or not _state["context"].pages:
        channel = (config.settings.browser_channel or "").strip()
        options: dict[str, Any] = {
            "user_data_dir": str(_profile_dir()),
            "headless": bool(config.settings.browser_headless),
        }
        if channel:
            # 系统已装的 Chromium 内核浏览器（chrome / msedge）：不下载、直接复用
            options["channel"] = channel
        _state["context"] = await _state["playwright"].chromium.launch_persistent_context(**options)
    pages = _state["context"].pages
    page = pages[0] if pages else await _state["context"].new_page()
    page.set_default_timeout(max(1, config.settings.browser_timeout_sec) * 1000)
    _state["page"] = page
    return page


def _launch_error(exc: Exception) -> ToolResult:
    text = str(exc)
    if "Executable doesn't exist" in text or "playwright install" in text:
        return ToolResult.failure(
            ERR_UNSUPPORTED,
            "Chromium 还没下载。首次使用需要执行一次：\n"
            "  agent\\.venv\\Scripts\\python.exe -m playwright install chromium\n"
            "（只需要一次，之后从用户数据目录复用）\n"
            "下载不通的内网/离线机器可以改用系统浏览器："
            "在 .env 设 AIDA_AGENT_BROWSER_CHANNEL=chrome（或 msedge）。",
        )
    if isinstance(exc, ImportError) or "No module named 'playwright'" in text:
        return ToolResult.failure(
            ERR_UNSUPPORTED,
            "未安装 playwright。在 agent 目录执行：pip install -e .[browser]",
        )
    return ToolResult.failure(ERR_EXEC_FAILED, f"浏览器启动失败：{type(exc).__name__}: {text}")


async def _with_page(action):
    """统一的"拿页面 → 执行 → 错误归一"包装。"""
    disabled = _check_enabled()
    if disabled is not None:
        return disabled
    async with _lock:
        try:
            page = await _ensure_page()
            return await action(page)
        except Exception as exc:  # 浏览器侧异常种类极多，全部转成可读失败
            if isinstance(exc, (ImportError, ModuleNotFoundError)) or "playwright" in str(exc):
                return _launch_error(exc)
            logger.warning("浏览器操作失败：%s", exc)
            return ToolResult.failure(ERR_EXEC_FAILED, f"浏览器操作失败：{type(exc).__name__}: {exc}")


# --------------------------------------------------------------------- 工具实现

async def browser_open(url: str) -> ToolResult:
    if not isinstance(url, str) or not url.strip():
        return ToolResult.failure(ERR_EXEC_FAILED, "url 不能为空")

    async def action(page):
        try:
            response = await page.goto(url.strip(), wait_until="domcontentloaded")
        except Exception as exc:
            if "Timeout" in type(exc).__name__:
                return ToolResult.failure(ERR_TIMEOUT, f"打开页面超时（{config.settings.browser_timeout_sec}s）：{url}")
            raise
        title = await page.title()
        status = response.status if response else "?"
        return ToolResult.success(
            f"已打开：{title or '(无标题)'}\nURL：{page.url}\nHTTP {status}\n"
            f"可以用 browser_extract 取正文，用 browser_click/browser_fill 操作页面。",
            data={"url": page.url, "title": title, "status": status},
        )

    return await _with_page(action)


async def browser_goto(url: str) -> ToolResult:
    return await browser_open(url)


async def browser_click(selector: str) -> ToolResult:
    if not isinstance(selector, str) or not selector.strip():
        return ToolResult.failure(ERR_EXEC_FAILED, "selector 不能为空（支持 CSS 或 Playwright 文本选择器）")

    async def action(page):
        target = selector.strip()
        try:
            await page.click(target)
        except Exception as exc:
            if "Timeout" in type(exc).__name__:
                # 超时基本等于"没找到可点的元素"，把候选元素告诉模型，便于它改选择器
                hint = await _hint(page)
                return ToolResult.failure(ERR_EXEC_FAILED, f"点击超时，没找到可点击元素：{target}\n{hint}")
            raise
        title = await page.title()
        return ToolResult.success(
            f"已点击：{target}\n当前页面：{title or '(无标题)'}（{page.url}）",
            data={"selector": target, "url": page.url, "title": title},
        )

    return await _with_page(action)


async def browser_fill(selector: str, value: str) -> ToolResult:
    if not isinstance(selector, str) or not selector.strip():
        return ToolResult.failure(ERR_EXEC_FAILED, "selector 不能为空")
    text = "" if value is None else str(value)

    async def action(page):
        try:
            await page.fill(selector.strip(), text)
        except Exception as exc:
            if "Timeout" in type(exc).__name__:
                hint = await _hint(page)
                return ToolResult.failure(ERR_EXEC_FAILED, f"填写超时，没找到输入框：{selector}\n{hint}")
            raise
        # 只回长度，不回内容：填进去的可能是密码
        return ToolResult.success(
            f"已填写 {selector.strip()}（{len(text)} 字符，内容不回显）。",
            data={"selector": selector.strip(), "chars": len(text)},
        )

    return await _with_page(action)


async def browser_screenshot(path: str = "") -> ToolResult:
    async def action(page):
        if path and str(path).strip():
            target = Path(str(path).strip()).expanduser()
            if not target.is_absolute():
                target = Path.cwd() / target
            target.parent.mkdir(parents=True, exist_ok=True)
        else:
            target = _screenshot_dir() / f"{ulid()}.png"
        await page.screenshot(path=str(target), full_page=True)
        size = target.stat().st_size if target.exists() else 0
        return ToolResult.success(
            f"已截图：{target}（{size} 字节）\n需要看图时用 read_file 读它的路径不行，"
            "直接把这个路径告诉用户即可。",
            data={"path": str(target), "bytes": size, "url": page.url},
        )

    return await _with_page(action)


async def browser_extract(selector: str = "", max_chars: int = 0) -> ToolResult:
    limit = max_chars if isinstance(max_chars, int) and max_chars > 0 else config.settings.browser_extract_chars

    async def action(page):
        target = (selector or "").strip() or "body"
        try:
            locator = page.locator(target).first
            text = await locator.inner_text(timeout=max(1, config.settings.browser_timeout_sec) * 1000)
        except Exception as exc:
            if "Timeout" in type(exc).__name__:
                hint = await _hint(page)
                return ToolResult.failure(ERR_EXEC_FAILED, f"没找到元素：{target}\n{hint}")
            raise
        text = (text or "").strip()
        truncated = len(text) > limit
        body = text[:limit] if truncated else text
        if truncated:
            body += f"\n…[正文已截断，原文 {len(text)} 字符；可换更精确的 selector]"
        return ToolResult.success(
            f"页面正文（{page.url}）：\n{body or '(空)'}",
            data={"url": page.url, "chars": len(text), "selector": target},
            truncated=truncated, bytes_=len(text.encode("utf-8")),
        )

    return await _with_page(action)


async def browser_close() -> ToolResult:
    async with _lock:
        closed = False
        for key in ("context", "playwright"):
            handle = _state.get(key)
            if handle is not None:
                try:
                    await (handle.close() if key == "context" else handle.stop())
                except Exception:  # 关闭失败不影响下一次重建
                    pass
                _state[key] = None
                closed = True
        _state["page"] = None
    return ToolResult.success("浏览器已关闭。" if closed else "浏览器本来就没打开。")


async def _hint(page) -> str:
    """点不到元素时给点线索：标题 + 前几个可交互元素。"""
    try:
        title = await page.title()
        buttons = await page.locator("a, button, input, textarea").all_inner_texts()
        candidates = [text.strip().replace("\n", " ") for text in buttons if text and text.strip()][:8]
        head = f"当前页面：{title or '(无标题)'}（{page.url}）"
        if candidates:
            head += "\n页面上的可交互元素：" + "、".join(candidates)
        return head
    except Exception:
        return ""


async def shutdown() -> None:
    """进程退出时收尾（FastAPI lifespan 调用）。"""
    try:
        await browser_close()
    except Exception:
        pass
