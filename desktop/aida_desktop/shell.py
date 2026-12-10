"""窗口壳：Edge 应用窗口 + 启动画面 + 托盘 + 单实例 + 开机自启（P6.3）。

为什么不是 Tauri / Electron / pywebview：
  - Tauri 需要 Rust + MSVC 工具链，本机与目标构建机都没有（安装要数 GB）；
  - 任务卡明确禁止在没有结论前引入 Electron（~150MB 且多一套 Chromium）；
  - pywebview 在本机加载 pythonnet 失败（.NET Framework 4.8 已装，仍报
    "Failed to resolve Python.Runtime.Loader.Initialize"），属于环境硬阻塞。

最终方案：用系统自带的 Edge 以 `--app=` 模式打开，得到无地址栏的应用窗口
（Chromium 内核与 WebView2 同源），配一个独立的 user-data-dir 保证登录态隔离。
窗口/托盘/单实例/自启四项能力都在，安装包只多一个 tkinter（约 10MB）。

交互约定：
  - 双击后先出启动画面（tkinter，1 秒内可见），后端就绪再开应用窗口
  - 关窗口 = 收到托盘（M2 验收 4：任务继续）；托盘「退出」才真正结束进程
  - 第二次双击：唤起已运行实例的应用窗口，不再起一套服务
"""

from __future__ import annotations

import ctypes
import os
import shutil
import queue
import subprocess
import sys
import threading
import time
from pathlib import Path

from . import __version__
from .launcher import StartupError, Supervisor
from .settings import Settings

MUTEX_NAME = "Local\\AIDA.Desktop.SingleInstance"
EVENT_NAME = "Local\\AIDA.Desktop.Activate"
WINDOW_TITLE = "AIDA · 个人 AI Agent"

EDGE_CANDIDATES = [
    Path(os.environ.get("ProgramFiles(x86)", r"C:\Program Files (x86)"))
    / "Microsoft" / "Edge" / "Application" / "msedge.exe",
    Path(os.environ.get("ProgramFiles", r"C:\Program Files"))
    / "Microsoft" / "Edge" / "Application" / "msedge.exe",
    Path(os.environ.get("LOCALAPPDATA", "")) / "Microsoft" / "Edge" / "Application" / "msedge.exe",
]


def find_edge() -> Path | None:
    for candidate in EDGE_CANDIDATES:
        if candidate.is_file():
            return candidate
    found = shutil.which("msedge")
    return Path(found) if found else None


def find_native_shell(settings: Settings) -> Path | None:
    """原生壳（.NET 8 + WebView2）。打包后在安装目录根下；开发时在 dotnet 输出目录。"""
    candidates = [
        settings.install_dir / "AIDA.Shell.exe",
        Path(__file__).resolve().parent.parent / "shell-native" / "bin" / "Release"
        / "net8.0-windows" / "win-x64" / "publish" / "AIDA.Shell.exe",
    ]
    for candidate in candidates:
        if candidate.is_file():
            return candidate
    return None


def acquire_single_instance() -> tuple[int, bool]:
    kernel32 = ctypes.windll.kernel32
    handle = kernel32.CreateMutexW(None, False, MUTEX_NAME)
    already = kernel32.GetLastError() == 183  # ERROR_ALREADY_EXISTS
    return handle, already


def signal_existing() -> None:
    kernel32 = ctypes.windll.kernel32
    event = kernel32.OpenEventW(0x0002, False, EVENT_NAME)  # EVENT_MODIFY_STATE
    if event:
        kernel32.SetEvent(event)
        kernel32.CloseHandle(event)


def set_autostart(enabled: bool) -> bool:
    try:
        import winreg

        key_path = r"Software\Microsoft\Windows\CurrentVersion\Run"
        with winreg.OpenKey(winreg.HKEY_CURRENT_USER, key_path, 0, winreg.KEY_SET_VALUE) as key:
            if enabled:
                winreg.SetValueEx(key, "AIDA", 0, winreg.REG_SZ, f'"{sys.executable}" --minimized')
            else:
                try:
                    winreg.DeleteValue(key, "AIDA")
                except FileNotFoundError:
                    pass
        return True
    except Exception:  # noqa: BLE001
        return False


def autostart_enabled() -> bool:
    try:
        import winreg

        key_path = r"Software\Microsoft\Windows\CurrentVersion\Run"
        with winreg.OpenKey(winreg.HKEY_CURRENT_USER, key_path, 0, winreg.KEY_READ) as key:
            value, _ = winreg.QueryValueEx(key, "AIDA")
            return bool(value)
    except Exception:  # noqa: BLE001
        return False


def make_icon():
    """程序图标：深蓝圆角底 + 白色 A。用代码画，避免二进制资源进仓库。"""
    from PIL import Image, ImageDraw

    size = 256
    image = Image.new("RGBA", (size, size), (0, 0, 0, 0))
    draw = ImageDraw.Draw(image)
    draw.rounded_rectangle((8, 8, size - 8, size - 8), radius=54, fill=(43, 108, 246, 255))
    draw.line((70, 196, 128, 64), fill=(255, 255, 255, 255), width=18)
    draw.line((128, 64, 186, 196), fill=(255, 255, 255, 255), width=18)
    draw.line((94, 150, 162, 150), fill=(255, 255, 255, 255), width=16)
    return image


class Splash:
    """启动画面：tkinter 不依赖 .NET，1 秒内能出来，失败时就在原地显示日志尾部。"""

    def __init__(self, logs_dir: Path):
        import tkinter as tk

        self.logs_dir = logs_dir
        self.root = tk.Tk()
        self.root.title(WINDOW_TITLE)
        self.root.overrideredirect(True)
        self.root.configure(bg="#f6f7f9")
        self.root.attributes("-topmost", True)
        width, height = 460, 240
        screen_w = self.root.winfo_screenwidth()
        screen_h = self.root.winfo_screenheight()
        self.root.geometry(f"{width}x{height}+{(screen_w - width) // 2}+{(screen_h - height) // 3}")

        tk.Label(self.root, text="AIDA", font=("Segoe UI", 30, "bold"),
                 fg="#2b6cf6", bg="#f6f7f9").pack(pady=(46, 6))
        self.status = tk.Label(self.root, text="正在启动本地服务…", font=("Microsoft YaHei", 10),
                               fg="#7a828f", bg="#f6f7f9", wraplength=400, justify="center")
        self.status.pack(pady=(2, 8))
        self.detail = tk.Label(self.root, text="", font=("Consolas", 8), fg="#8a2b2b",
                               bg="#f6f7f9", wraplength=420, justify="left")
        self.detail.pack(pady=(0, 6))
        self.open_logs = tk.Button(self.root, text="打开日志目录", command=self._open_logs,
                                   relief="flat", bg="#e8eefc", fg="#2b6cf6", cursor="hand2")
        self.exit_button = tk.Button(self.root, text="退出", command=self.destroy,
                                     relief="flat", bg="#f0f1f4", fg="#4a5160", cursor="hand2")
        # 后台线程不能直接碰 Tk：命令入队，由主线程每 100ms 取一次执行
        self._commands: queue.Queue = queue.Queue()
        self.root.after(100, self._drain)
        self._dots = 0
        self._animate()

    def _drain(self) -> None:
        while True:
            try:
                command = self._commands.get_nowait()
            except queue.Empty:
                break
            try:
                command()
            except Exception:  # noqa: BLE001 - 窗口已销毁
                pass
        try:
            self.root.after(100, self._drain)
        except Exception:  # noqa: BLE001
            pass

    def _animate(self) -> None:
        self._dots = (self._dots + 1) % 4
        if str(self.status.cget("text")).startswith("正在启动"):
            self.status.configure(text="正在启动本地服务" + "." * self._dots)
        self.root.after(500, self._animate)

    def _open_logs(self) -> None:
        try:
            os.startfile(str(self.logs_dir))  # noqa: S606
        except Exception:  # noqa: BLE001
            pass

    def set_status(self, text: str) -> None:
        self.root.after(0, lambda: self.status.configure(text=text))

    def show_error(self, message: str) -> None:
        self._commands.put(lambda: self._apply_error(message))

    def _apply_error(self, message: str) -> None:
        def apply() -> None:
            # 失败时恢复标题栏：overrideredirect 的窗口没有关闭按钮，
            # 用户只能杀进程；这里要有可见的退出途径
            self.root.overrideredirect(False)
            self.root.deiconify()
            self.status.configure(text="启动失败", fg="#8a2b2b")
            self.detail.configure(text=message[-1200:])
            self.open_logs.pack(pady=(0, 10))
            self.exit_button.pack(pady=(0, 14))
            self.root.protocol("WM_DELETE_WINDOW", self.destroy)
            self.root.attributes("-topmost", True)
            self.root.lift()
        apply()

    def hide(self) -> None:
        """启动成功：只隐藏，**不销毁**。

        主循环（mainloop）是 App 的存活期；销毁 root 会让 mainloop 返回，
        被 run() 当成"用户退出"，于是刚打开窗口就把后端杀了——这正是
        1.0.0 首次启动报 ERR_CONNECTION_REFUSED 的原因。
        """
        self._commands.put(self.root.withdraw)

    def destroy(self) -> None:
        self._commands.put(self.root.destroy)

    # 兼容旧调用名：退出流程用 close()
    close = destroy

    def mainloop(self) -> None:
        self.root.mainloop()


class EdgeWindow:
    """用 Edge 的 --app 模式当应用窗口；独立 user-data-dir 保存登录态。"""

    def __init__(self, settings: Settings):
        self.settings = settings
        self.process: subprocess.Popen | None = None
        self.native = find_native_shell(settings)
        self.edge = find_edge()

    def alive(self) -> bool:
        return self.process is not None and self.process.poll() is None

    def open(self, url: str) -> bool:
        if self.alive() and self.focus():
            return True
        if self.native:
            profile = self.settings.data_dir / "browser-native"
            profile.mkdir(parents=True, exist_ok=True)
            window = self.settings.get("window", {}) or {}
            command = [
                str(self.native),
                f"--url={url}",
                f"--profile={profile}",
                f"--title={WINDOW_TITLE}",
                f"--width={int(window.get('width', 1280))}",
                f"--height={int(window.get('height', 860))}",
            ]
            # WebView2 会在 TEMP 下建临时文件：受管环境/沙箱常把它设成不可写。
            # 指到 <data>/tmp（本来就随应用创建）比依赖系统 TEMP 稳。
            temp = self.settings.data_dir / "tmp"
            temp.mkdir(parents=True, exist_ok=True)
            env = dict(os.environ)
            env["TEMP"] = str(temp)
            env["TMP"] = str(temp)
            self.process = subprocess.Popen(command, close_fds=True, env=env)  # noqa: S603 - 自带壳
            return True
        if not self.edge:
            # 没有原生壳也没有 Edge：退回默认浏览器，功能仍可用
            import webbrowser

            webbrowser.open(url)
            return False
        profile = self.settings.data_dir / "browser"
        profile.mkdir(parents=True, exist_ok=True)
        window = self.settings.get("window", {}) or {}
        size = f"{int(window.get('width', 1280))},{int(window.get('height', 860))}"
        command = [
            str(self.edge),
            f"--app={url}",
            f"--user-data-dir={profile}",
            f"--window-size={size}",
            "--no-first-run",
            "--no-default-browser-check",
            "--disable-features=msEdgeSidebarV2",
            "--disable-sync",
        ]
        self.process = subprocess.Popen(command, close_fds=True)  # noqa: S603 - 本机浏览器
        return True

    def focus(self) -> bool:
        """按标题找窗口并置前；返回是否找到。

        标题用完全相等匹配：IDE 的窗口标题里也可能出现 "AIDA"（项目名），
        子串匹配会把用户切到别的窗口去。
        """
        user32 = ctypes.windll.user32
        found = {"value": False}

        def callback(hwnd, _):
            length = user32.GetWindowTextLengthW(hwnd)
            if length <= 0:
                return True
            buffer = ctypes.create_unicode_buffer(length + 1)
            user32.GetWindowTextW(hwnd, buffer, length + 1)
            if buffer.value.strip() == WINDOW_TITLE:
                user32.ShowWindow(hwnd, 9)  # SW_RESTORE
                user32.SetForegroundWindow(hwnd)
                found["value"] = True
                return False
            return True

        user32.EnumWindows(ctypes.WINFUNCTYPE(ctypes.c_bool, ctypes.c_void_p, ctypes.c_void_p)(callback), 0)
        return found["value"]

    def close(self) -> None:
        if self.process and self.process.poll() is None:
            subprocess.run(["taskkill", "/F", "/T", "/PID", str(self.process.pid)],
                           capture_output=True, timeout=10)
        self.process = None

    def install_hint(self) -> str:
        if self.native or self.edge:
            return ""
        return "（未找到内置浏览器，已改用系统默认浏览器打开）"


class DesktopApp:
    def __init__(self, settings: Settings):
        self.settings = settings
        self.supervisor = Supervisor(settings)
        self.window = EdgeWindow(settings)
        self.tray = None
        self.quitting = False
        self.splash: Splash | None = None
        self._activate_handle = None

    # ------------------------------------------------------------------ 入口

    def run(self, minimized: bool = False) -> int:
        _mutex, already = acquire_single_instance()
        if already:
            signal_existing()
            return 0
        self._create_activate_event()

        self.splash = Splash(self.settings.logs_dir)
        if minimized:
            self.splash.root.withdraw()
        self._start_tray()
        threading.Thread(target=self._boot, name="aida-boot", daemon=True).start()
        self.splash.mainloop()
        # mainloop 结束 = 用户选择退出（或启动失败后关掉窗口）
        self.window.close()
        self.supervisor.stop()
        return 0

    # ------------------------------------------------------------------ 启动

    def _boot(self) -> None:
        splash = self.splash
        assert splash is not None
        try:
            self.supervisor.start()
        except StartupError as exc:
            splash.show_error(f"{exc.component} 启动失败\n{exc.detail}")
            return
        except Exception as exc:  # noqa: BLE001
            splash.show_error(f"启动失败：{exc}")
            return

        target = self.supervisor.login_url() or f"{self.supervisor.url()}#/chat"
        opened = self.window.open(target)
        # 只隐藏启动画面，不能销毁：mainloop 一结束 App 就会走退出流程
        splash.hide()
        if not opened:
            self._notify("已用系统浏览器打开；安装 Microsoft Edge 可获得独立窗口体验")
        threading.Thread(target=self._watch_window, name="aida-window", daemon=True).start()

    def _watch_window(self) -> None:
        """窗口被关掉后不退出：服务留在托盘，点托盘「打开 AIDA」再开。

        托盘创建失败（例如受限桌面/作业对象禁止 Shell_NotifyIcon）时退化为
        "关窗口即退出"：没有托盘还常驻，用户就只剩任务管理器能结束进程了。
        """
        while not self.quitting:
            if self.window.process is not None and not self.window.alive():
                self.window.process = None
                if self.tray is None:
                    self.quit()
                else:
                    self._notify("窗口已关闭，AIDA 仍在托盘运行")
                return
            time.sleep(2)

    # ------------------------------------------------------------------ 托盘

    def open_app(self, _icon=None, _item=None) -> None:
        if self.quitting:
            return
        if self.supervisor.backend_port == 0:
            # 服务还没起来：重新走一遍启动
            threading.Thread(target=self._boot, name="aida-boot-retry", daemon=True).start()
            return
        target = self.supervisor.login_url() or f"{self.supervisor.url()}#/chat"
        self.window.open(target)

    def _start_tray(self) -> None:
        try:
            import pystray
            from pystray import Menu, MenuItem
        except Exception as exc:  # noqa: BLE001
            self._log(f"托盘不可用（未安装 pystray）：{exc}")
            return

        def open_folder(path: Path):
            try:
                os.startfile(str(path))  # noqa: S606
            except Exception:  # noqa: BLE001
                pass

        def restart(_icon=None, _item=None):
            try:
                self.supervisor.restart_in_place()
                self.window.close()
                self.open_app()
            except Exception as exc:  # noqa: BLE001
                self._notify(f"重启失败：{exc}")

        def check_update(_icon=None, _item=None):
            threading.Thread(target=lambda: self._maybe_check_update(manual=True),
                             daemon=True).start()

        def toggle_autostart(icon, _item):
            enabled = not autostart_enabled()
            if set_autostart(enabled):
                self.settings.set("autoStart", enabled)
                self.settings.save_user_config()
                icon.update_menu()
            else:
                self._notify("开机自启设置失败（注册表不可写）")

        menu = Menu(
            MenuItem("打开 AIDA", self.open_app, default=True),
            MenuItem("打开数据目录", lambda: open_folder(self.settings.data_dir)),
            MenuItem("打开日志目录", lambda: open_folder(self.settings.logs_dir)),
            MenuItem("重启服务", restart),
            MenuItem("检查更新", check_update),
            MenuItem("开机自启", toggle_autostart, checked=lambda _item: autostart_enabled()),
            MenuItem("关于", lambda: self._notify(f"AIDA {__version__}\n{self.settings.data_dir}")),
            MenuItem("退出", lambda: self.quit()),
        )
        icon = pystray.Icon("aida", make_icon(), "AIDA", menu)
        self.tray = icon

        def run_tray() -> None:
            try:
                icon.run()
            except Exception as exc:  # noqa: BLE001 - 受限桌面可能禁止创建托盘窗口
                self._log(f"托盘启动失败（退化为关窗口即退出）：{exc}")
                self.tray = None

        threading.Thread(target=run_tray, name="aida-tray", daemon=True).start()

    def _log(self, message: str) -> None:
        try:
            self.settings.logs_dir.mkdir(parents=True, exist_ok=True)
            with open(self.settings.logs_dir / "launcher.log", "a", encoding="utf-8") as handle:
                handle.write(f"{time.strftime('%Y-%m-%d %H:%M:%S')} {message}\n")
        except OSError:
            pass

    def _notify(self, message: str) -> None:
        try:
            if self.tray:
                self.tray.notify(message, "AIDA")
        except Exception:  # noqa: BLE001
            pass

    # ------------------------------------------------------------------ 单实例

    def _create_activate_event(self) -> None:
        kernel32 = ctypes.windll.kernel32
        self._activate_handle = kernel32.CreateEventW(None, False, False, EVENT_NAME)
        threading.Thread(target=self._wait_activate, name="aida-activate", daemon=True).start()

    def _wait_activate(self) -> None:
        kernel32 = ctypes.windll.kernel32
        while not self.quitting:
            if kernel32.WaitForSingleObject(self._activate_handle, 1000) == 0:
                self.open_app()

    # ------------------------------------------------------------------ 更新

    def _maybe_check_update(self, manual: bool = False) -> None:
        from . import updater

        manifest_url = str(self.settings.get("update.manifestUrl", "") or "")
        if not manifest_url:
            if manual:
                self._notify("未配置更新地址（update.manifestUrl）")
            return
        try:
            manifest = updater.fetch_manifest(manifest_url)
            if not manifest:
                if manual:
                    self._notify("更新服务器不可达")
                return
            if not updater.is_newer(manifest.get("version", ""), __version__):
                if manual:
                    self._notify(f"已是最新版本 {__version__}")
                return
            if manual:
                staged = updater.download_and_stage(manifest, self.settings)
                if staged:
                    self._notify(f"已下载 {manifest['version']}，退出后自动安装")
            else:
                self._notify(f"发现新版本 {manifest.get('version')}（托盘「检查更新」可下载）")
        except Exception as exc:  # noqa: BLE001
            if manual:
                self._notify(f"检查更新失败：{exc}")

    # ------------------------------------------------------------------ 退出

    def quit(self) -> None:
        if self.quitting:
            return
        self.quitting = True
        try:
            if self.tray:
                self.tray.stop()
        except Exception:  # noqa: BLE001
            pass
        self.window.close()
        if self.splash:
            self.splash.close()
