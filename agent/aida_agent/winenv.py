"""Windows 桌面能力自检。

沙箱终端（Cursor / VS Code 的集成终端，本质是 Chromium 的服务进程）会给子进程
一个**低完整性令牌 + 带 UI 限制的 JOB 对象**。这种环境里：

- ``os.startfile`` 不报错；
- 进程也确实被创建出来（进程列表能看到）；
- 但窗口挂不到交互桌面，打包应用（Win11 记事本）等不到前台窗口就自行退出。

实测结论：**Low 完整性本身不致命**（很多 Low IL 进程照样能开窗），真正致命的是
JOB 带 ``JOB_OBJECT_UILIMIT_DESKTOP`` / ``HANDLES``——那种 JOB 里的进程连窗口都
建不出来。所以判定以"能否 CreateWindowEx"为准，Low IL 只作为附带提示。

用户的感受就是"点了没反应"或"闪一下就消失"。所以启动时先自检一次，把结论写进
日志和工具返回里，别让人对着空白屏幕猜。

只做诊断，不参与权限判定。
"""

from __future__ import annotations

import ctypes
import os
from ctypes import wintypes
from pathlib import Path

_INTEGRITY = {
    0x0000: "Untrusted",
    0x1000: "Low",
    0x2000: "Medium",
    0x2100: "MediumPlus",
    0x3000: "High",
    0x4000: "System",
}

_TOKEN_QUERY = 0x0008
_TOKEN_INTEGRITY_LEVEL = 25
_PROCESS_QUERY_LIMITED_INFORMATION = 0x1000
_WS_POPUP = 0x80000000


def _setup() -> tuple[object, object, object]:
    kernel32 = ctypes.WinDLL("kernel32", use_last_error=True)
    advapi32 = ctypes.WinDLL("advapi32", use_last_error=True)
    user32 = ctypes.WinDLL("user32", use_last_error=True)

    kernel32.GetCurrentProcess.restype = wintypes.HANDLE
    kernel32.OpenProcess.argtypes = [wintypes.DWORD, wintypes.BOOL, wintypes.DWORD]
    kernel32.OpenProcess.restype = wintypes.HANDLE
    kernel32.CloseHandle.argtypes = [wintypes.HANDLE]
    kernel32.IsProcessInJob.argtypes = [wintypes.HANDLE, wintypes.HANDLE,
                                        ctypes.POINTER(wintypes.BOOL)]

    advapi32.OpenProcessToken.argtypes = [wintypes.HANDLE, wintypes.DWORD,
                                          ctypes.POINTER(wintypes.HANDLE)]
    advapi32.GetTokenInformation.argtypes = [wintypes.HANDLE, ctypes.c_int, ctypes.c_void_p,
                                             wintypes.DWORD, ctypes.POINTER(wintypes.DWORD)]
    advapi32.GetSidSubAuthorityCount.argtypes = [ctypes.c_void_p]
    advapi32.GetSidSubAuthorityCount.restype = ctypes.POINTER(ctypes.c_ubyte)
    advapi32.GetSidSubAuthority.argtypes = [ctypes.c_void_p, wintypes.DWORD]
    advapi32.GetSidSubAuthority.restype = ctypes.POINTER(wintypes.DWORD)

    user32.CreateWindowExW.argtypes = [wintypes.DWORD, wintypes.LPCWSTR, wintypes.LPCWSTR,
                                       wintypes.DWORD, ctypes.c_int, ctypes.c_int,
                                       ctypes.c_int, ctypes.c_int, wintypes.HWND,
                                       wintypes.HMENU, wintypes.HINSTANCE, ctypes.c_void_p]
    user32.CreateWindowExW.restype = wintypes.HWND
    user32.DestroyWindow.argtypes = [wintypes.HWND]
    return kernel32, advapi32, user32


def _integrity(kernel32, advapi32) -> int | None:
    handle = kernel32.GetCurrentProcess()
    token = wintypes.HANDLE()
    if not advapi32.OpenProcessToken(handle, _TOKEN_QUERY, ctypes.byref(token)):
        return None
    try:
        size = wintypes.DWORD(0)
        advapi32.GetTokenInformation(token, _TOKEN_INTEGRITY_LEVEL, None, 0, ctypes.byref(size))
        if not size.value:
            return None
        buf = ctypes.create_string_buffer(size.value)
        if not advapi32.GetTokenInformation(token, _TOKEN_INTEGRITY_LEVEL, buf, size,
                                            ctypes.byref(size)):
            return None
        sid = ctypes.cast(buf, ctypes.POINTER(ctypes.c_void_p))[0]
        count = advapi32.GetSidSubAuthorityCount(sid)[0]
        if not count:
            return None
        return int(advapi32.GetSidSubAuthority(sid, count - 1)[0])
    finally:
        kernel32.CloseHandle(token)


def _in_job(kernel32) -> bool:
    flag = wintypes.BOOL(False)
    if not kernel32.IsProcessInJob(kernel32.GetCurrentProcess(), None, ctypes.byref(flag)):
        return False
    return bool(flag)


def _window_probe(user32) -> tuple[bool, int]:
    """建一个不可见窗口（WS_POPUP 不带 WS_VISIBLE，不会闪）。

    JOB 带 ``JOB_OBJECT_UILIMIT_DESKTOP`` / ``HANDLES`` 时这一步会直接拒绝访问，
    比"试启动一个 exe 看它活没活"快得多，也不产生任何副作用。
    """
    hwnd = user32.CreateWindowExW(0, "STATIC", "aida-probe", _WS_POPUP, 0, 0, 10, 10,
                                  None, None, None, None)
    if hwnd:
        user32.DestroyWindow(hwnd)
        return True, 0
    return False, ctypes.get_last_error()


def probe() -> dict[str, object]:
    """返回 {integrity_rid, integrity, in_job, can_create_window, window_error}。"""
    if os.name != "nt":
        return {"supported": False}
    kernel32, advapi32, user32 = _setup()
    rid = _integrity(kernel32, advapi32)
    can, err = _window_probe(user32)
    return {
        "supported": True,
        "integrity_rid": rid,
        "integrity": _INTEGRITY.get(rid or 0, hex(rid) if rid is not None else "?"),
        "in_job": _in_job(kernel32),
        "can_create_window": can,
        "window_error": err,
    }


def gui_limitation() -> str:
    """有桌面限制就返回一句人话，正常则返回空串。

    判定顺序按"能说明问题"的强弱：连窗口都建不出来 → 一定是 UI 受限的 JOB；
    能建窗口但只是 Low 完整性 → 大多数程序还行，打包应用（Win11 记事本）风险高。
    """
    info = probe()
    if not info.get("supported"):
        return ""
    if not info.get("can_create_window"):
        return (f"当前进程无法创建窗口（错误码 {info.get('window_error')}）："
                "它被限制在带 UI 限制的 JOB 里，GUI 程序能启动但窗口挂不到桌面。")
    rid = info.get("integrity_rid") or 0
    if rid >= 0x3000:
        return ("当前进程是**提权上下文**（High/System）。Win11 记事本这类 MSIX 打包应用"
                "在提权进程下无法激活（进程起来就退），而且提权运行本身风险更大。"
                "请用普通双击启动（不要选「以管理员身份运行」）。")
    if rid == 0x1000:
        return ("当前进程是 Low 完整性级别，GUI 程序在里面画不出窗口。"
                "最常见的原因是用了 .venv\\Scripts\\python.exe —— 那个文件是 venv 的"
                "转发器 stub，在本机被降级成 Low（真正的基础解释器是 Medium）。"
                "请改用 scripts\\start-agent.cmd 启动，它会自动换成基础解释器 + PYTHONPATH。")
    return ""


def describe() -> str:
    info = probe()
    if not info.get("supported"):
        return "非 Windows，跳过桌面自检"
    parts = [f"完整性={info.get('integrity')}",
             f"JOB={'是' if info.get('in_job') else '否'}",
             f"可建窗口={'是' if info.get('can_create_window') else '否'}"]
    if not info.get("can_create_window"):
        parts.append(f"错误码={info.get('window_error')}")
    return "，".join(parts)


def launcher_hint() -> str:
    """给出"怎么重启才正常"的一句话，路径按仓库位置算，不写死。"""
    try:
        script = Path(__file__).resolve().parents[2] / "scripts" / "start-agent.cmd"
    except IndexError:  # pragma: no cover - 目录结构异常时兜底
        return "请用普通 cmd 窗口重新启动 agent（不要用 IDE 的集成终端）。"
    return (f"按 Win+R，粘贴 {script} 回车（会自动检查 8000 端口是否被旧 agent 占用），"
            "在新窗口里重开 agent 后再试。")
