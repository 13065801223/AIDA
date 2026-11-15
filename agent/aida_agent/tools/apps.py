"""应用与系统信息工具：open_app / close_app / system_info。

- open_app：``os.startfile``（ShellExecute），支持 App Paths 里的可执行名、
  完整路径、文件与 URL；免确认（白名单，见权限引擎 TOOL_POLICY）。
  **必须核验**：startfile 只表示"命令提交成功"，进程有没有真的起来要自己查。
  在受限终端/沙箱里（Cursor、VS Code 的集成终端、服务、计划任务）GUI 进程会静默退出，
  不核验就会同时骗模型和用户：卡片写"已启动"，屏幕上一个窗口都没有。
- close_app：``taskkill``，先温和（WM_CLOSE）失败再 /F；确认级操作，判定在 Java。
- system_info：纯标准库采集。
"""

from __future__ import annotations

import os
import platform
import shutil
import subprocess
import time
from pathlib import Path

from .. import winenv
from .encoding import decode_bytes
from .result import ERR_EXEC_FAILED, ERR_INVALID_ARGUMENT, ERR_UNSUPPORTED, ToolResult


def _run_cmd(args: list[str], timeout: int = 20) -> tuple[int, str]:
    result = subprocess.run(args, capture_output=True, timeout=timeout)
    return result.returncode, (decode_bytes(result.stdout) + decode_bytes(result.stderr)).strip()


# 等新进程出现的时间窗（stub / 启动器较重的应用可能慢一点）
LAUNCH_CONFIRM_TIMEOUT_SEC = 2.0
# 进程出现后再等它把窗口画出来的时间（GUI 程序真正"能用"的标志是有可见窗口）
LAUNCH_WINDOW_TIMEOUT_SEC = 3.0
_LAUNCH_POLL_INTERVAL_SEC = 0.2
ERR_LAUNCH_NOT_CONFIRMED = "LAUNCH_NOT_CONFIRMED"


def _visible_windows(pid: int) -> list[str]:
    """枚举该进程的可见顶层窗口标题。

    **"进程在跑"不等于"打开了"**：受限环境里 GUI 进程能创建、但窗口挂不到桌面，
    或者干脆画不出窗口就自己退出。只有拿到可见窗口才算真的打开。
    """
    if os.name != "nt":
        return []
    try:
        import ctypes
        from ctypes import wintypes

        user32 = ctypes.WinDLL("user32", use_last_error=True)
        user32.IsWindowVisible.argtypes = [wintypes.HWND]
        user32.GetWindowTextW.argtypes = [wintypes.HWND, wintypes.LPWSTR, ctypes.c_int]
        user32.GetWindowThreadProcessId.argtypes = [wintypes.HWND,
                                                    ctypes.POINTER(wintypes.DWORD)]
        user32.EnumWindows.argtypes = [ctypes.c_void_p, wintypes.LPARAM]

        titles: list[str] = []

        @ctypes.WINFUNCTYPE(wintypes.BOOL, wintypes.HWND, wintypes.LPARAM)
        def callback(hwnd, _lparam):
            owner = wintypes.DWORD(0)
            user32.GetWindowThreadProcessId(hwnd, ctypes.byref(owner))
            if owner.value == pid and user32.IsWindowVisible(hwnd):
                buf = ctypes.create_unicode_buffer(256)
                user32.GetWindowTextW(hwnd, buf, 256)
                titles.append(buf.value or "(无标题)")
            return True

        user32.EnumWindows(callback, 0)
        return titles
    except Exception:  # noqa: BLE001  枚举失败不能影响启动判定
        return []


def _parse_tasklist(text: str, image_name: str) -> set[str]:
    """从 ``tasklist /FO CSV`` 输出里解析同名进程的 PID。

    只用标准库：为了一次进程查询引入 pywin32/psutil 不值得。
    CSV 形如 ``"notepad.exe","1234","Console","1","12,345 K"``。
    """
    pids: set[str] = set()
    wanted = image_name.lower()
    for line in text.splitlines():
        parts = [part.strip().strip('"') for part in line.split('","')]
        if len(parts) >= 2 and parts[0].strip().strip('"').lower() == wanted:
            pid = parts[1].strip().strip('"')
            if pid.isdigit():
                pids.add(pid)
    return pids


def _tasklist(args: list[str]) -> str:
    try:
        result = subprocess.run(["tasklist", *args, "/FO", "CSV", "/NH"],
                                capture_output=True, timeout=8)
        return decode_bytes(result.stdout)
    except (OSError, subprocess.SubprocessError):
        return ""


def _pids_of(image_name: str) -> set[str]:
    return _parse_tasklist(_tasklist(["/FI", f"IMAGENAME eq {image_name}"]), image_name)


def _wait_new_pid(image_name: str, before: set[str], timeout: float = LAUNCH_CONFIRM_TIMEOUT_SEC) -> str | None:
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        fresh = _pids_of(image_name) - before
        if fresh:
            return sorted(fresh)[0]
        time.sleep(_LAUNCH_POLL_INTERVAL_SEC)
    return None


# ---------------------------------------------------------------- 启动方式
# 四种入口在不同环境下成败不同：
#   ShellExecute —— 最常用，直接由当前进程激活目标；
#   CreateProcess —— 绕过 shell，对"ShellExecute 被拦"的环境有时能成；
#   cmd start —— 经 cmd.exe 再转发一层，令牌略有差别；
#   explorer 委托 —— 把路径交给**桌面上已经在跑的 explorer**去创建进程，父进程
#                    和令牌都不是我们的，所以 UI 受限/低完整性环境里往往只有它能成。
def _launch_shell(candidate: str) -> bool:
    try:
        os.startfile(candidate)  # noqa: S606  ShellExecute，参数不经 shell 解析
        return True
    except (OSError, FileNotFoundError):
        return False


def _launch_process(candidate: str) -> bool:
    try:
        subprocess.Popen([candidate], close_fds=True)
        return True
    except OSError:
        return False


def _launch_cmd_start(candidate: str) -> bool:
    try:
        subprocess.run(["cmd", "/c", "start", "", candidate],
                       capture_output=True, timeout=6)
        return True
    except subprocess.TimeoutExpired:
        # start 有时会挂住（例如目标不存在时弹了错误框），但进程可能已经起来了，
        # 别在这里判死，交给后面的探测决定。
        return True
    except (OSError, subprocess.SubprocessError):
        return False


def _launch_via_explorer(candidate: str) -> bool:
    """交给已经在交互桌面上的 explorer.exe 去打开。

    explorer 是单实例：新的 explorer.exe 只把请求转给桌面上的那个，自己立刻退出，
    真正 CreateProcess 的是**桌面会话里的 explorer**（不同父进程、不同令牌）。
    所以沙箱/低完整性终端里直接起不来的 GUI 程序，走这条路常常能开。
    """
    try:
        subprocess.Popen(["explorer.exe", candidate], close_fds=True)
        return True
    except OSError:
        return False


_STRATEGIES: list[tuple[str, "object"]] = [
    ("ShellExecute", _launch_shell),
    ("CreateProcess", _launch_process),
    ("explorer 委托", _launch_via_explorer),
]


def _ordered_strategies() -> list[tuple[str, object]]:
    """按上下文给启动方式排序。

    提权进程（High/System）里直接 ShellExecute 打包应用会被系统拒绝激活，
    这时先把路径交给桌面上的 explorer（它是 Medium）代劳，成功率最高。
    """
    try:
        rid = winenv.probe().get("integrity_rid") or 0
    except Exception:  # noqa: BLE001
        rid = 0
    if rid >= 0x3000:
        return [pair for pair in _STRATEGIES if pair[0] == "explorer 委托"] + [
            pair for pair in _STRATEGIES if pair[0] != "explorer 委托"]
    return list(_STRATEGIES)


def _probe_start(image: str, before: set[str]) -> tuple[str, str | None, list[str]]:
    """推进一次"启动 → 出现进程 → 画出窗口"，返回 (状态, PID, 窗口标题)。

    状态：

    - ``started``   进程活着**且已有可见窗口**（真的打开了）
    - ``no_window`` 进程活着但等不到窗口（受限环境，或程序自己没画出来）
    - ``vanished``  进程出现又退出
    - ``none``      压根没出现

    只看"进程存活"是不够的：受限环境里 GUI 进程能创建、窗口却挂不到屏幕，
    这种情况下旧实现会报"已启动"，而用户屏幕上什么都没有。
    """
    if _wait_new_pid(image, before) is None:
        return "none", None, []

    deadline = time.monotonic() + LAUNCH_WINDOW_TIMEOUT_SEC
    while time.monotonic() < deadline:
        alive = _pids_of(image) - before
        if not alive:
            return "vanished", None, []
        for pid in alive:
            titles = _visible_windows(int(pid))
            if titles:
                return "started", pid, titles
        time.sleep(_LAUNCH_POLL_INTERVAL_SEC)

    alive = _pids_of(image) - before
    if alive:
        return "no_window", sorted(alive)[0], []
    return "vanished", None, []


def _launcher_hint() -> str:
    """启动方式提示（文案在 winenv 里，agent 启动日志也用它）。"""
    return winenv.launcher_hint()


def _window_blocked() -> bool:
    """连窗口都建不出来时，试启动只是浪费 10 多秒，直接给结论。"""
    try:
        return not winenv.probe().get("can_create_window", True)
    except Exception:  # noqa: BLE001  自检失败不影响正常启动
        return False


def open_app(name_or_path: str) -> ToolResult:
    if os.name != "nt":
        return ToolResult.failure(ERR_UNSUPPORTED, "open_app 仅支持 Windows")
    target = str(name_or_path or "").strip().strip('"')
    if not target:
        return ToolResult.failure(ERR_INVALID_ARGUMENT, "name_or_path 不能为空")

    if _window_blocked():
        return ToolResult.failure(
            ERR_LAUNCH_NOT_CONFIRMED,
            "当前进程无法创建窗口（它被限制在带 UI 限制的 JOB 里），GUI 程序在里面起不来，"
            "换哪种启动方式都没用。" + _launcher_hint(),
        )

    candidates: list[str] = []
    disk_path = Path(target)
    if disk_path.exists():
        candidates.append(str(disk_path))
    which = shutil.which(target)
    if which:
        candidates.append(which)
    candidates.append(target)

    strategies = _ordered_strategies()
    vanished: str | None = None
    no_window: tuple[str, str] | None = None
    last_attempts: list[str] = []

    for candidate in candidates:
        suffix = Path(candidate).suffix.lower()
        if suffix and suffix != ".exe":
            # 文档 / URL / 脚本：没有可核对的进程名，只能如实说"已提交"
            if _launch_shell(candidate):
                return ToolResult.success(
                    f"已提交打开请求：{candidate}（文档/URL 无法核验窗口）",
                    data={"launched": candidate, "verified": False},
                )
            continue

        # 无扩展名（notepad、mspaint…）按 <name>.exe 观察进程
        image = Path(candidate).name if suffix else f"{Path(candidate).name}.exe"
        before = _pids_of(image)
        attempts: list[str] = []
        last_attempts = attempts
        real_failures = 0

        for label, launcher in strategies:
            if not launcher(candidate):
                attempts.append(f"{label}=调用失败")
                continue
            state, pid, titles = _probe_start(image, before)
            if state == "started":
                note = "" if label == "ShellExecute" else f"，经 {label}"
                return ToolResult.success(
                    f"已打开：{candidate}（PID {pid}，窗口：{titles[0]}{note}）",
                    data={"launched": candidate, "pid": pid, "verified": True,
                          "window": titles[0], "strategy": label},
                )
            attempts.append(f"{label}=" + {
                "vanished": "进程闪退",
                "no_window": "进程在跑但无窗口",
                "none": "未出现",
            }[state])
            if state == "vanished":
                vanished = candidate
            if state == "no_window":
                no_window = (candidate, pid or "?")
            if state != "none":
                real_failures += 1
            # 进程起来了但画不出窗口 → 是环境拿不到桌面，换启动 API 也没用，别白等
            if state == "no_window" or real_failures >= 2:
                break
            # 没有新进程但原本就在跑：单实例应用（微信、钉钉…），再试也没意义
            if state == "none" and before:
                return ToolResult.success(
                    f"{image} 已在运行（未新起进程，可能是单实例应用）；窗口没出现可切到前台再试。",
                    data={"launched": candidate, "alreadyRunning": True, "verified": False},
                )

    if no_window:
        path, pid = no_window
        return ToolResult.failure(
            ERR_LAUNCH_NOT_CONFIRMED,
            f"{Path(path).name} 进程起来了（PID {pid}）却没有窗口，"
            f"{LAUNCH_WINDOW_TIMEOUT_SEC:.0f}s 内一次都没画出来（{'; '.join(last_attempts)}）。"
            "命令没错，是当前进程拿不到可用的桌面。" + _launcher_hint(),
        )

    if vanished:
        return ToolResult.failure(
            ERR_LAUNCH_NOT_CONFIRMED,
            f"{Path(vanished).name} 起来后立刻退出了，没有窗口。"
            f"已依次尝试：{'；'.join(last_attempts)}。"
            + (f"原因：{hint}" if hint else "GUI 进程没有可用桌面。")
            + " " + _launcher_hint(),
        )

    detail = f"（已尝试：{'；'.join(last_attempts)}）" if last_attempts else ""
    return ToolResult.failure(
        ERR_EXEC_FAILED,
        f"找不到或无法启动 “{target}”。可尝试给完整路径，或确认软件已安装。{detail}",
    )


def close_app(name_or_pid: str) -> ToolResult:
    if os.name != "nt":
        return ToolResult.failure(ERR_UNSUPPORTED, "close_app 仅支持 Windows")
    target = str(name_or_pid or "").strip()
    if not target:
        return ToolResult.failure(ERR_INVALID_ARGUMENT, "name_or_pid 不能为空")

    try:
        if target.isdigit():
            kind = f"PID {target}"
            graceful = ["taskkill", "/PID", target]
            force = ["taskkill", "/PID", target, "/F", "/T"]
        else:
            if not target.lower().endswith(".exe"):
                target = f"{target}.exe"
            kind = f"进程 {target}"
            graceful = ["taskkill", "/IM", target]
            force = ["taskkill", "/IM", target, "/F", "/T"]

        code, output = _run_cmd(graceful)
        if code == 0:
            return ToolResult.success(f"已请求结束 {kind}（温和关闭）：{output or '已发送关闭信号'}")

        lowered = output.lower()
        if "not found" in lowered or "找不到" in output or "没有运行" in output:
            return ToolResult.failure(ERR_EXEC_FAILED, f"未找到 {kind}：{output or '(无输出)'}")

        # 托盘类应用常拒绝 WM_CLOSE，降级强制结束整棵树
        code2, output2 = _run_cmd(force)
        if code2 == 0:
            return ToolResult.success(f"已强制结束 {kind}：{output2 or '已终止'}")
        return ToolResult.failure(
            ERR_EXEC_FAILED,
            f"结束 {kind} 失败。温和：{output or '(无输出)'}；强制：{output2 or '(无输出)'}",
        )
    except subprocess.TimeoutExpired:
        return ToolResult.failure(ERR_EXEC_FAILED, f"taskkill 超时（{target}）")
    except OSError as exc:
        return ToolResult.failure(ERR_EXEC_FAILED, f"无法执行 taskkill：{exc}")


def system_info() -> ToolResult:
    lines = [
        f"主机名：{platform.node()}",
        f"操作系统：{platform.system()} {platform.release()} (build {platform.version()})",
        f"架构：{platform.machine()}",
        f"处理器：{platform.processor() or '(未识别)'}",
        f"Python：{platform.python_version()}",
        f"用户：{os.getenv('USERNAME', '?')}",
        f"主目录：{Path.home()}",
        # 模型被问"为什么打不开窗口"时，这一行能直接给它答案
        f"桌面能力：{winenv.describe()}{'（' + winenv.gui_limitation() + '）' if winenv.gui_limitation() else ''}",
    ]
    return ToolResult.success("\n".join(lines), data={"hostname": platform.node()})
