"""M2 单测：任务清单、后台命令、取消信号、token 预算、浏览器降级。

刻意不启动真实浏览器/Redis：这几块的价值在"边界行为"（清单被模型写脏、
命令超时转后台、取消信号只收紧、缺依赖时给可执行的修复提示），
用假对象就能钉死；真实链路交给 E2E 脚本。
"""

from __future__ import annotations

import asyncio
import sys
import time

import pytest

from aida_agent.config import settings
from aida_agent.graph import cancel as cancel_signal
from aida_agent.graph import nodes
from aida_agent.tools import bg, browser, execute_tool, has_tool, shell, todo, tool_schemas
from aida_agent.tools.result import ToolResult

# 沙箱里 ping 走不通（网络栈隔离），用解释器自身 sleep 制造"慢命令"：
# 与 ping 相比它更可控，也不依赖任何外部端口。
SLOW_3S = f'"{sys.executable}" -c "import time; time.sleep(3)"'
SLOW_8S = f'"{sys.executable}" -c "import time; time.sleep(8)"'


# --------------------------------------------------------------------- 任务清单

def test_todo_normalize_tolerates_model_output():
    items = todo.normalize([
        {"id": "a", "title": "拉取提交", "status": "in_progress"},
        {"id": "b", "title": "生成日报", "status": "DONE", "note": "Desktop/日报.md"},
        "顺手整理桌面",
        {"id": "c", "title": "", "status": "pending"},          # 空标题丢弃
        {"id": "d", "title": "写文件", "status": "乱写"},        # 状态回落 pending
    ])
    assert [item["title"] for item in items] == ["拉取提交", "生成日报", "顺手整理桌面", "写文件"]
    assert items[1]["status"] == todo.DONE
    assert items[2]["id"] == "t3"
    assert items[3]["status"] == todo.PENDING
    assert items[1]["note"] == "Desktop/日报.md"


def test_todo_render_marks_progress():
    text = todo.render_for_prompt([
        {"id": "a", "title": "拉取提交", "status": "done"},
        {"id": "b", "title": "生成日报", "status": "in_progress"},
    ])
    assert "[x] 拉取提交" in text
    assert "[>] 生成日报" in text
    assert "1/2" in text


def test_todo_write_is_state_tool_not_handler():
    assert has_tool("todo_write")
    # 直接执行必须报错：它只能由图节点处理，否则清单改了但没发事件
    result = asyncio.run(execute_tool("todo_write", {"todos": []}))
    assert not result.ok
    assert "图节点" in result.preview


def test_tool_schemas_include_m2_tools():
    names = {spec["function"]["name"] for spec in tool_schemas()}
    for name in ("todo_write", "bash_output", "browser_open", "browser_click", "browser_fill"):
        assert name in names, name


class _FakeSink:
    def __init__(self) -> None:
        self.events: list[tuple[str, dict]] = []

    def emit(self, event: str, data: dict | None = None) -> None:
        self.events.append((event, data or {}))


def test_apply_todo_emits_event_and_patches_state():
    sink = _FakeSink()
    result, patch = nodes._apply_todo(
        {"todos": [{"id": "a", "title": "步骤一", "status": "done"}]},
        {"run_id": "r1", "session_id": "s1"}, sink, "r1")
    assert result.ok
    assert patch["todos"][0]["title"] == "步骤一"
    event, data = sink.events[0]
    assert event == "todo.updated"
    assert data["done"] == 1 and data["total"] == 1


def test_todos_injected_as_transient_system_message():
    """清单必须进提示词，但不能写进历史（否则每步都多一份）。"""
    from langchain_core.messages import HumanMessage, SystemMessage

    original = [SystemMessage(content="sys"), HumanMessage(content="hi")]
    merged = nodes._with_todos(original, [{"id": "a", "title": "取 Git 提交", "status": "in_progress"}])

    assert len(merged) == 3
    assert merged[0].content == "sys"
    assert "取 Git 提交" in merged[1].content
    assert merged[2].content == "hi"
    assert len(original) == 2, "不得原地修改传入的消息列表"

    # 没有清单时不插任何东西
    assert nodes._with_todos(original, []) == original


# --------------------------------------------------------------------- 后台命令

def test_bash_explicit_background_then_output(fake_home):
    result = shell.run_bash(SLOW_3S, run_in_background=True)
    assert result.ok, result.preview
    task_id = result.data["bgTaskId"]
    assert task_id

    task = bg.get(task_id)
    assert task is not None
    assert bg.wait(task, 15), "后台命令应在 15s 内结束"

    output = shell.read_output(task_id, 4000, 0)
    assert output.ok, output.preview
    assert output.data["status"] == "COMPLETED"

    # 列表带输出尾部：前端面板据此显示"跑到哪一行"
    views = bg.list_tasks()
    mine = next(item for item in views if item["id"] == task_id)
    assert "tail" in mine and mine["status"] == "COMPLETED"


def test_bash_auto_background_when_slow(fake_home, monkeypatch):
    # 把"自动转后台"的阈值压到 1s，避免测试真的等 30s
    monkeypatch.setattr(settings, "auto_background_sec", 1)
    monkeypatch.setattr(settings, "bash_timeout_sec", 60)
    started = time.time()
    result = shell.run_bash(SLOW_3S)
    elapsed = time.time() - started

    assert result.ok, result.preview
    assert "后台" in result.preview
    assert result.data["bgTaskId"]
    assert elapsed < 4, f"前台不应等满整条命令（实际 {elapsed:.1f}s）"
    task = bg.get(result.data["bgTaskId"])
    assert bg.wait(task, 20)


def test_bash_timeout_kills_and_reports(fake_home, monkeypatch):
    monkeypatch.setattr(settings, "auto_background_sec", 0)  # 关闭自动转后台
    monkeypatch.setattr(settings, "bash_timeout_sec", 1)
    result = shell.run_bash(SLOW_8S)
    assert not result.ok
    assert "超时" in result.preview


def test_bash_output_offset_past_end(fake_home):
    """offset 越过末尾要明确说"已到末尾"，不能报"暂无输出"（模型会以为任务没输出）。"""
    result = shell.run_bash(f'"{sys.executable}" -c "print(\'hello\')"', run_in_background=True)
    assert result.ok, result.preview
    task = bg.get(result.data["bgTaskId"])
    assert bg.wait(task, 10)
    output = shell.read_output(task.id, 200, 9999)
    assert output.ok, output.preview
    assert "已到输出末尾" in output.preview
    assert "共 " in output.preview


def test_bash_output_unknown_task():
    result = shell.read_output("bg-not-exist")
    assert not result.ok
    assert "找不到后台任务" in result.preview


# --------------------------------------------------------------------- 权限分类

def test_powershell_readonly_cmdlets_not_confirm():
    """只读/只输出的 cmdlet 不能触发审批（Java BuiltinRules 的镜像用例）。"""
    from aida_agent.policy import builtin

    commands = [
        "[Console]::OutputEncoding=[Text.Encoding]::UTF8; Set-Location D:////parctice////AIDA; "
        "git branch -a -v; git status -s",
        "Get-Content -Encoding UTF8 C:////temp////aida_log.txt | Out-String -Width 200",
        "Write-Output ([Environment]::GetFolderPath('Desktop'))",
        "Set-Location D:////parctice////AIDA",
        "Start-Sleep -Seconds 1; Write-Host done",
    ]
    for command in commands:
        level, reason = builtin.classify_bash(command)
        assert level == builtin.ALLOW, f"{command} -> {level} / {reason}"


def test_powershell_mutating_cmdlets_still_confirm():
    from aida_agent.policy import builtin

    commands = [
        "Remove-Item C:////temp////x.txt -Force",
        "Out-File -FilePath C:////temp////x.txt -InputObject hi",
        "Set-Content -Path C:////temp////x.txt -Value hi",
        "Stop-Process -Id 1234",
        "Move-Item a.txt b.txt",
        "Set-Location D:////x; Remove-Item y.txt",
    ]
    for command in commands:
        level, reason = builtin.classify_bash(command)
        assert level == builtin.CONFIRM, f"{command} -> {level} / {reason}"


# --------------------------------------------------------------------- 取消信号

class _FakeRedis:
    def __init__(self) -> None:
        self.data: dict[str, str] = {}

    async def get(self, key: str):
        return self.data.get(key)

    async def set(self, key: str, value: str, ex: int = 0):
        self.data[key] = value
        return True

    async def aclose(self):
        return None


def test_cancel_signal_only_tightens(monkeypatch):
    fake = _FakeRedis()
    monkeypatch.setattr(settings, "cancel_check_enabled", True)
    monkeypatch.setattr(cancel_signal, "_client", fake)

    async def scenario():
        assert not await cancel_signal.is_cancelled("r1")
        await cancel_signal.request("r1")
        assert await cancel_signal.is_cancelled("r1")
        with pytest.raises(cancel_signal.RunCancelled):
            await cancel_signal.check("r1")

    asyncio.run(scenario())


def test_cancel_signal_failure_is_fail_open(monkeypatch):
    """Redis 抖动按"未取消"处理：不能因为读不到标记就把正常任务杀掉。"""

    class Broken:
        async def get(self, key: str):
            raise RuntimeError("redis down")

    monkeypatch.setattr(settings, "cancel_check_enabled", True)
    monkeypatch.setattr(cancel_signal, "_client", Broken())
    assert asyncio.run(cancel_signal.is_cancelled("r2")) is False


# --------------------------------------------------------------------- 预算

def test_merge_usage_from_chunk():
    """usage 只在开了 stream_usage 才会随流回来；合并逻辑要取最新累计值。"""

    class Chunk:
        usage_metadata = {"input_tokens": 100, "output_tokens": 45, "total_tokens": 145}

    merged = nodes._merge_usage({}, Chunk())
    assert merged == {"input_tokens": 100, "output_tokens": 45, "total_tokens": 145}
    # 后续 chunk 没带 usage 时不能把已有值清掉
    assert nodes._merge_usage(merged, object()) == merged


def test_chat_model_enables_stream_usage(monkeypatch):
    """不显式打开，OpenAI 兼容端点的 token 记账恒为 0（maxTokens 会失效）。"""
    from aida_agent.llm.client import ModelSpec, build_chat_model

    monkeypatch.setattr(settings, "llm_stream_usage", True)
    model = build_chat_model(ModelSpec(base_url="http://127.0.0.1:9/v1", api_key="k",
                                       model="m", temperature=0, max_tokens=0))
    assert model.stream_usage is True

    monkeypatch.setattr(settings, "llm_stream_usage", False)
    model = build_chat_model(ModelSpec(base_url="http://127.0.0.1:9/v1", api_key="k",
                                       model="m", temperature=0, max_tokens=0))
    assert model.stream_usage is False


def test_token_guard_stops_on_budget():
    state = {
        "messages": [],
        "step": 1,
        "usage": {"input_tokens": 900, "output_tokens": 200},
        "limits": {"maxSteps": 10, "maxTokens": 1000},
    }
    update = asyncio.run(nodes.token_guard(state, {}))
    assert update["error"] == "RUN_TOKEN_LIMIT"


def test_token_guard_allows_without_budget():
    state = {"messages": [], "step": 1, "usage": {"total_tokens": 50}, "limits": {"maxSteps": 10}}
    update = asyncio.run(nodes.token_guard(state, {}))
    assert "error" not in update


# --------------------------------------------------------------------- 浏览器

def test_browser_disabled_returns_actionable_error(monkeypatch):
    monkeypatch.setattr(settings, "browser_enabled", False)
    result = asyncio.run(browser.browser_open("https://example.com"))
    assert not result.ok
    assert "关闭" in result.preview


def test_browser_missing_dependency_hint(monkeypatch):
    monkeypatch.setattr(settings, "browser_enabled", True)

    async def boom():
        raise ModuleNotFoundError("No module named 'playwright'")

    monkeypatch.setattr(browser, "_ensure_page", boom)
    result = asyncio.run(browser.browser_open("https://example.com"))
    assert not result.ok
    assert "playwright" in result.preview


def test_browser_fill_never_echoes_value(monkeypatch):
    class FakeLocator:
        async def fill(self, selector, value):
            return None

    class FakePage:
        async def fill(self, selector, value):
            return None

        async def title(self):
            return "登录"

        url = "https://example.com/login"
        is_closed = lambda self: False  # noqa: E731

    async def fake_page():
        return FakePage()

    monkeypatch.setattr(settings, "browser_enabled", True)
    monkeypatch.setattr(browser, "_ensure_page", fake_page)
    result = asyncio.run(browser.browser_fill("#password", "super-secret"))
    assert result.ok
    assert "super-secret" not in result.preview
    assert "12 字符" in result.preview


def test_tool_result_contract_unchanged():
    ok = ToolResult.success("x")
    assert ok.ok and ok.bytes == 1
    bad = ToolResult.failure("E", "boom")
    assert not bad.ok and bad.error_code == "E"
