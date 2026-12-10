"""启动器：编排 Java 后端与 Python agent（P6.2）。

时序：
  1. 选端口（后端/agent 各一个空闲端口）
  2. 起后端 → 等 /api/v1/system/health 就绪（上限 90s）
  3. 起 agent → 等 /health 返回 {"status":"UP"}（上限 90s）
  4. 壳打开窗口；失败时窗口直接显示"启动失败 + 日志尾部"，而不是白屏
  5. 退出时按 RUN.md §4 的顺序回收：后端 → agent（前端窗口先关）

崩溃自愈：后台巡检发现进程退出就按 2s/4s/8s 退避重拉，连续 3 次失败后停止并记日志
（避免"配置错了 → 无限重启 → 日志刷爆磁盘"）。
"""

from __future__ import annotations

import json
import os
import threading
import time
import urllib.error
import urllib.request
from pathlib import Path

from . import ports, procs
from .settings import Settings


class StartupError(RuntimeError):
    def __init__(self, component: str, detail: str):
        super().__init__(f"{component} 启动失败：{detail}")
        self.component = component
        self.detail = detail


class Supervisor:
    def __init__(self, settings: Settings):
        self.settings = settings
        self.backend: procs.ChildProcess | None = None
        self.agent: procs.ChildProcess | None = None
        self.backend_port = 0
        self.agent_port = 0
        self.stopping = threading.Event()
        self._monitor: threading.Thread | None = None
        self._restarts = {"backend": 0, "agent": 0}
        self.last_error = ""

    # ------------------------------------------------------------------ 启动

    def start(self) -> None:
        self.settings.ensure_dirs()
        config = self.settings.config
        self.backend_port = ports.pick(int(config.get("serverPort", 18080)))
        self.agent_port = ports.pick(int(config.get("agentPort", 18000)))
        if self.agent_port == self.backend_port:
            self.agent_port = ports.pick(self.agent_port + 1)

        # 端口可能因占用而漂移。把"这一轮实际用的地址"落成文件，
        # OpenClaw 的 ACP 进程读它即可，不必把 8080/18080 写死在别人的配置里。
        self._write_runtime_info()

        # 两个进程互不依赖：并行拉起，整体启动时间从"后端+agent"降为"较慢的那个"
        errors: list[BaseException] = []

        def boot(target) -> None:
            try:
                target()
            except BaseException as exc:  # noqa: BLE001 - 收集后在主线程抛出
                errors.append(exc)

        threads = [threading.Thread(target=boot, args=(self._start_backend,), daemon=True),
                   threading.Thread(target=boot, args=(self._start_agent,), daemon=True)]
        for thread in threads:
            thread.start()
        for thread in threads:
            thread.join()
        if errors:
            raise errors[0]

        self._monitor = threading.Thread(target=self._watch, name="aida-supervisor", daemon=True)
        self._monitor.start()

    def _write_runtime_info(self) -> None:
        """把本轮实际端口写进 <data>/desktop/runtime.json，供 ACP 进程自动发现。"""
        payload = {
            "backendUrl": self.url().rstrip("/"),
            "backendPort": self.backend_port,
            "agentUrl": f"http://127.0.0.1:{self.agent_port}",
            "agentPort": self.agent_port,
            "dataDir": str(self.settings.data_dir),
            "pid": os.getpid(),
            "updatedAt": time.strftime("%Y-%m-%d %H:%M:%S"),
        }
        target = self.settings.data_dir / "desktop" / "runtime.json"
        try:
            target.parent.mkdir(parents=True, exist_ok=True)
            temp = target.with_suffix(".tmp")
            temp.write_text(json.dumps(payload, ensure_ascii=False, indent=2), encoding="utf-8")
            temp.replace(target)
        except OSError as exc:
            self._log(f"写入 runtime.json 失败（OpenClaw 可能读不到端口）：{exc}")

    def _start_backend(self) -> None:
        settings = self.settings
        env = procs.default_env()
        env.update({
            "AIDA_PROFILE": "desktop",
            "AIDA_SERVER_ADDRESS": "127.0.0.1",
            "AIDA_SERVER_PORT": str(self.backend_port),
            "AIDA_DATA_DIR": str(settings.data_dir),
            "AIDA_INSTALL_DIR": str(settings.install_dir),
            "AIDA_AGENT_BASE_URL": f"http://127.0.0.1:{self.agent_port}",
            "AIDA_INTERNAL_TOKEN": settings.secrets["internalToken"],
            "AIDA_JWT_SECRET": settings.secrets["jwtSecret"],
            "AIDA_ADMIN_USERNAME": str(settings.get("admin.username", "aida")),
            "AIDA_LOG_LEVEL": str(settings.get("logLevel", "INFO")),
            # 桌面版：登录令牌 30 天，避免"用着用着被踢回登录页"
            "AIDA_JWT_ACCESS_TTL": str(settings.get("auth.accessTtl", "30d")),
        })
        for key, value in (settings.get("env", {}) or {}).items():
            if value is not None:
                env[str(key)] = str(value)

        java = settings.java_exe()
        tmp_dir = settings.data_dir / "tmp"
        tmp_dir.mkdir(parents=True, exist_ok=True)
        env.setdefault("TEMP", str(tmp_dir))
        env.setdefault("TMP", str(tmp_dir))
        command = [str(java), f"-Djava.io.tmpdir={tmp_dir}"]
        command.extend(settings.get("backend.jvmArgs", []) or [])
        command.extend(["-jar", str(settings.backend_jar())])
        self.backend = procs.ChildProcess("backend", command, settings.install_dir, env,
                                          settings.logs_dir / "backend.log")
        self.backend.start()
        url = f"http://127.0.0.1:{self.backend_port}/api/v1/system/health"
        if not procs.wait_health(url, timeout=90):
            detail = self.backend.tail(60) or "(没有日志输出)"
            raise StartupError("后端", detail)

    def _start_agent(self) -> None:
        settings = self.settings
        env = procs.default_env()
        agent_data = settings.data_dir / "agent"
        env.update({
            "AIDA_AGENT_HOST": "127.0.0.1",
            "AIDA_AGENT_PORT": str(self.agent_port),
            "AIDA_AGENT_INTERNAL_TOKEN": settings.secrets["internalToken"],
            "AIDA_AGENT_BACKEND_INTERNAL_TOKEN": settings.secrets["internalToken"],
            "AIDA_AGENT_BACKEND_BASE_URL": f"http://127.0.0.1:{self.backend_port}",
            "AIDA_AGENT_DATA_DIR": str(agent_data),
            "AIDA_AGENT_CHECKPOINT_BACKEND": "sqlite",
            "AIDA_AGENT_CHECKPOINT_SQLITE_PATH": str(agent_data / "checkpoints.sqlite"),
            "AIDA_AGENT_CANCEL_BACKEND": "memory",
            "AIDA_AGENT_QDRANT_MODE": "local",
            "AIDA_AGENT_QDRANT_LOCAL_PATH": str(agent_data / "qdrant"),
            "AIDA_AGENT_SANDBOX_MODE": str(settings.get("agent.sandboxMode", "light")),
            # 不把 Chromium 打进安装包：用系统自带 Edge（Chromium 内核）。
            # 用户想用 Chrome 就在 desktop.json 里把 browserChannel 改成 chrome
            "AIDA_AGENT_BROWSER_CHANNEL": str(settings.get("agent.browserChannel", "msedge")),
            "AIDA_AGENT_LOG_LEVEL": str(settings.get("logLevel", "INFO")),
        })
        command, cwd, extra_env = self._agent_command(agent_data)
        env.update(extra_env)
        tmp_dir = settings.data_dir / "tmp"
        env["TEMP"] = str(tmp_dir)
        env["TMP"] = str(tmp_dir)
        for key, value in (settings.get("env", {}) or {}).items():
            if value is not None:
                env[str(key)] = str(value)
        self.agent = procs.ChildProcess("agent", command, cwd, env,
                                        settings.logs_dir / "agent.log")
        self.agent.start()
        url = f"http://127.0.0.1:{self.agent_port}/health"
        if not procs.wait_health(url, timeout=120, accept_json_key="status"):
            detail = self.agent.tail(60) or "(没有日志输出)"
            raise StartupError("agent", detail)

    def _agent_command(self, agent_data: Path) -> tuple[list[str], Path, dict[str, str]]:
        if not self.settings.dev:
            return [str(self.settings.install_dir / "agent" / "aida-agent.exe")], \
                self.settings.install_dir / "agent", {}
        agent_root = self.settings.install_dir / "agent"
        venv_python = agent_root / ".venv" / "Scripts" / "python.exe"
        # 与 scripts/dev-agent.cmd 相同的原因：venv 的 python.exe 是启动桩，
        # 某些机器上是低完整性进程，挂不上桌面；改用 pyvenv.cfg 里的基础解释器
        config = agent_root / ".venv" / "pyvenv.cfg"
        if config.is_file():
            for line in config.read_text(encoding="utf-8", errors="ignore").splitlines():
                if line.lower().startswith("home"):
                    home = line.split("=", 1)[1].strip()
                    base = Path(home) / "python.exe"
                    if base.is_file():
                        python_path = f"{agent_root};{agent_root / '.venv' / 'Lib' / 'site-packages'}"
                        return [str(base), "-m", "aida_agent"], agent_root, {"PYTHONPATH": python_path}
        return [str(venv_python), "-m", "aida_agent"], agent_root, {}

    # ------------------------------------------------------------------ 状态

    def url(self) -> str:
        return f"http://127.0.0.1:{self.backend_port}/"

    def login_url(self) -> str | None:
        """保留方法名给旧调用方；桌面版不再有"一次性票据自动登录"。

        是否免密由前端决定：main.ts 先试 /api/v1/auth/device（本机凭据 + 硬件指纹），
        失败就显示登录页。壳不参与鉴权，也就不存在"绕过密码"这件事。
        """
        return None

    def status(self) -> dict:
        return {
            "backend": "UP" if self.backend and self.backend.alive() else "DOWN",
            "agent": "UP" if self.agent and self.agent.alive() else "DOWN",
            "backendPort": self.backend_port,
            "agentPort": self.agent_port,
            "lastError": self.last_error,
        }

    # ------------------------------------------------------------------ 自愈

    def _watch(self) -> None:
        while not self.stopping.wait(3):
            if self.backend and not self.backend.alive() and self._restarts["backend"] < 3:
                self._restarts["backend"] += 1
                self._log(f"后端退出（code={self.backend.process.returncode if self.backend.process else '?'}），"
                          f"第 {self._restarts['backend']} 次重拉")
                time.sleep(2 * self._restarts["backend"])
                try:
                    self._start_backend()
                except StartupError as exc:
                    self.last_error = str(exc)
                    self._log(str(exc))
            if self.agent and not self.agent.alive() and self._restarts["agent"] < 3:
                self._restarts["agent"] += 1
                self._log(f"agent 退出（code={self.agent.process.returncode if self.agent.process else '?'}），"
                          f"第 {self._restarts['agent']} 次重拉")
                time.sleep(2 * self._restarts["agent"])
                try:
                    self._start_agent()
                except StartupError as exc:
                    self.last_error = str(exc)
                    self._log(str(exc))

    def _log(self, message: str) -> None:
        try:
            with open(self.settings.logs_dir / "launcher.log", "a", encoding="utf-8") as handle:
                handle.write(f"{time.strftime('%Y-%m-%d %H:%M:%S')} {message}\n")
        except OSError:
            pass

    # ------------------------------------------------------------------ 停止

    def stop(self) -> None:
        self.stopping.set()
        # 顺序按 RUN.md §4：先停产生流量的一方（窗口已由壳关闭）→ 后端 → agent
        if self.backend:
            self.backend.stop()
        if self.agent:
            self.agent.stop()

    def restart_in_place(self) -> None:
        self.stopping.set()
        if self.backend:
            self.backend.stop()
        if self.agent:
            self.agent.stop()
        self.stopping.clear()
        self._restarts = {"backend": 0, "agent": 0}
        self.start()


def http_json(url: str, timeout: float = 3.0) -> dict | None:
    try:
        with urllib.request.urlopen(url, timeout=timeout) as response:  # noqa: S310
            import json
            return json.loads(response.read().decode("utf-8", errors="replace"))
    except (urllib.error.URLError, TimeoutError, OSError, ValueError):
        return None
