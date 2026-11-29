"""轻量沙箱：Windows Job Object + 受限令牌 + 环境与目录圈禁。

设计口径（M5-P4，任务卡"先轻后重"）：

- **管什么**：资源（内存、进程数、CPU 时间/速率）、进程树生命周期、环境变量、
  工作目录。管这些是为了"一条命令炸内存时，AIDA 主进程和用户机器还活着"。
- **不管什么**：文件系统 ACL 隔离。真正的"这个进程只能读这些目录"需要
  AppContainer 或 WSL2，见 ``docs/M5-沙箱设计.md``——那是重量方案，本轮不实现。
  文件写权限仍由 Java 权限引擎（CONFIRM/DENY）与用户审批把关。

三道防线，任何一道不可用都按配置决定"拒绝执行"还是"降级裸跑"：

1. **Job Object**：``JOB_OBJECT_LIMIT_PROCESS_MEMORY / JOB_MEMORY / ACTIVE_PROCESS``
   + ``KILL_ON_JOB_CLOSE``。进程先以挂起态创建、进作业、再恢复运行——没有
   "创建后到入作业之间"的窗口期。
2. **看门狗**：每 250ms 查作业的峰值内存与累计 CPU 时间，超限即
   ``TerminateJobObject``。作业的内存上限只能让分配失败（进程未必立刻死），
   看门狗负责"真的终止"，两者是互补而不是重复。
3. **降权**：``CreateRestrictedToken(DISABLE_MAX_PRIVILEGE | LUA_TOKEN)`` 后
   ``CreateProcessAsUser``。实测非提权进程也能用（关键是令牌句柄要
   ``TOKEN_ALL_ACCESS``）；失败则记 ``token=inherited`` 继续，不假装降权成功。

POSIX 上退化为 ``setrlimit``（RLIMIT_AS/CPU/NPROC）+ 新会话，语义接近，够单测用。
"""

from __future__ import annotations

import logging
import os
import shutil
import subprocess
import sys
import threading
import time
from dataclasses import dataclass
from pathlib import Path
from typing import IO, Any

from . import config

logger = logging.getLogger(__name__)

MODE_OFF = "off"
MODE_LIGHT = "light"


class SandboxUnavailable(RuntimeError):
    """沙箱不可用（创建作业/进程失败）。调用方按 fail-closed 配置决定是否执行。"""


# --------------------------------------------------------------------------- 配置视图

@dataclass(frozen=True)
class Limits:
    memory_mb: int
    cpu_seconds: float
    cpu_rate_pct: int
    max_processes: int
    drop_privileges: bool
    sanitize_env: bool

    @property
    def memory_bytes(self) -> int:
        return max(0, self.memory_mb) * 1024 * 1024

    @property
    def memory_trigger_bytes(self) -> int:
        """看门狗真正动手的阈值（预算 × 比例）。

        为什么不在"刚好等于预算"时才杀：作业的内存上限只会让分配**失败**，
        进程通常在峰值碰到 100% 之前就死于 MemoryError（连异常对象本身都要分配内存），
        结果是"被内存按住"被误报成"命令自己崩了"。提前一点动手，既能稳定终止，
        也留出解释与日志的空间。
        """
        if self.memory_bytes <= 0:
            return 0
        ratio = float(getattr(config.settings, "sandbox_memory_kill_ratio", 0.9) or 0.9)
        ratio = min(0.99, max(0.3, ratio))
        return int(self.memory_bytes * ratio)


def mode() -> str:
    value = str(getattr(config.settings, "sandbox_mode", MODE_LIGHT) or MODE_LIGHT).strip().lower()
    return value if value in (MODE_OFF, MODE_LIGHT) else MODE_LIGHT


def enabled() -> bool:
    return mode() == MODE_LIGHT


def fail_closed() -> bool:
    return bool(getattr(config.settings, "sandbox_fail_closed", True))


def limits_for(target: str) -> Limits:
    s = config.settings
    if target == "mcp":
        # MCP 服务是常驻进程（node/npx），CPU 预算没有意义；只限内存与进程数
        return Limits(memory_mb=int(s.sandbox_mcp_memory_mb), cpu_seconds=0,
                      cpu_rate_pct=0, max_processes=int(s.sandbox_mcp_max_processes),
                      drop_privileges=bool(s.sandbox_mcp_drop_privileges),
                      sanitize_env=False)
    return Limits(memory_mb=int(s.sandbox_bash_memory_mb),
                  cpu_seconds=float(s.sandbox_bash_cpu_seconds),
                  cpu_rate_pct=int(s.sandbox_cpu_rate_pct),
                  max_processes=int(s.sandbox_max_processes),
                  drop_privileges=bool(s.sandbox_drop_privileges),
                  sanitize_env=True)


# --------------------------------------------------------------------------- 目录与环境

def sandbox_root() -> Path:
    """沙箱专用目录（临时文件、工作目录都在这里）。"""
    configured = str(getattr(config.settings, "sandbox_root", "") or "").strip()
    if configured:
        root = Path(configured).expanduser()
    else:
        root = Path(config.settings.data_dir).expanduser() / "sandbox"
    if not root.is_absolute():
        root = Path.cwd() / root
    for sub in ("tmp", "work"):
        (root / sub).mkdir(parents=True, exist_ok=True)
    return root


def allowed_roots() -> list[Path]:
    """允许作为工作目录的根。默认：主目录 + 工作区 + 沙箱目录。"""
    raw = str(getattr(config.settings, "sandbox_allowed_roots", "") or "").strip()
    roots: list[Path] = []
    if raw:
        for item in raw.split(","):
            item = item.strip()
            if item:
                roots.append(Path(item).expanduser().resolve())
    if not roots:
        roots.append(Path.home().resolve())
        workspace = str(getattr(config.settings, "workspace_root", "") or "").strip()
        if workspace:
            roots.append(Path(workspace).expanduser().resolve())
        roots.append(sandbox_root().resolve())
    return roots


def resolve_cwd(cwd: str | os.PathLike[str] | None) -> Path:
    """工作目录圈禁：不在允许根之内就拒绝（返回的是真实路径，防 ``..`` 绕过）。"""
    candidate = Path(cwd).expanduser() if cwd else Path.home()
    try:
        resolved = candidate.resolve()
    except OSError as exc:  # 路径不可解析（盘符不存在等）
        raise SandboxUnavailable(f"工作目录不可用：{candidate}（{exc}）") from exc
    if not resolved.is_dir():
        raise SandboxUnavailable(f"工作目录不存在：{resolved}")
    for root in allowed_roots():
        if resolved == root or root in resolved.parents:
            return resolved
    raise SandboxUnavailable(
        f"工作目录 {resolved} 不在允许范围内（{', '.join(str(r) for r in allowed_roots())}）；"
        "需要放开请配置 AIDA_AGENT_SANDBOX_ALLOWED_ROOTS")


#: 无论配置如何都不会传给子进程的环境变量前缀（AIDA 自己的密钥都在这一层）
_ENV_DENY_PREFIXES = (
    "AIDA_", "OPENAI_", "ANTHROPIC_", "DEEPSEEK_", "DASHSCOPE_", "GITHUB_", "AWS_",
    "AZURE_", "HF_", "BOCHA_", "AMAP_", "MINIO_", "MYSQL_", "REDIS_",
)
_ENV_DENY_KEYWORDS = ("TOKEN", "SECRET", "PASSWORD", "PASSWD", "CREDENTIAL", "APIKEY", "API_KEY",
                      "PRIVATE_KEY", "ACCESS_KEY")


def build_env(target: str = "bash", base: dict[str, str] | None = None) -> dict[str, str]:
    """构造子进程环境：去掉密钥类变量，TEMP/TMP 指向沙箱目录。

    用的是"黑名单"而不是"白名单"：白名单会把 ``JAVA_HOME`` 这类开发必需变量也砍掉，
    结果是 ``mvn``/``gradle`` 在 AIDA 里跑不起来——那不是安全，是坏掉。
    已知会承载密钥的变量（AIDA 自己下发的、云厂商的）都在黑名单里。
    """
    limits = limits_for(target)
    source = dict(base if base is not None else os.environ)
    if not limits.sanitize_env:
        return source
    env: dict[str, str] = {}
    for key, value in source.items():
        upper = key.upper()
        if any(upper.startswith(prefix) for prefix in _ENV_DENY_PREFIXES):
            continue
        if any(word in upper for word in _ENV_DENY_KEYWORDS):
            continue
        env[key] = value
    tmp = sandbox_root() / "tmp"
    env["TEMP"] = str(tmp)
    env["TMP"] = str(tmp)
    return env


def describe(target: str = "bash") -> dict[str, Any]:
    """给工具结果/日志用的沙箱自述（排障时第一眼要看这个）。"""
    limits = limits_for(target)
    return {
        "mode": mode(),
        "target": target,
        "memoryMb": limits.memory_mb,
        "cpuSeconds": limits.cpu_seconds,
        "cpuRatePct": limits.cpu_rate_pct,
        "maxProcesses": limits.max_processes,
        "dropPrivileges": limits.drop_privileges,
        "sanitizeEnv": limits.sanitize_env,
    }


# --------------------------------------------------------------------------- 进程抽象

class SandboxedProcess:
    """与 ``subprocess.Popen`` 对齐的最小接口（bg.py 只用到这几个方法）。"""

    def __init__(self, pid: int, job: Any = None, handle: Any = None, thread: Any = None,
                 memory_limit_bytes: int = 0):
        self.pid = pid
        self.memory_limit_bytes = memory_limit_bytes
        self.returncode: int | None = None
        self.kill_reason: str = ""
        self.token_mode = "inherited"
        # 观测值：峰值内存与累计 CPU（排障与"是否触顶"的判定都靠它们）
        self.peak_memory: int = 0
        self.cpu_seconds: float = 0.0
        self.memory_ceiling_hit: bool = False
        self._job = job
        self._handle = handle
        self._thread = thread

    # -- 查询 ---------------------------------------------------------------
    def poll(self) -> int | None:
        if self.returncode is not None:
            return self.returncode
        if self._handle is None:
            return None
        code = _win_wait(self._handle, 0)
        if code is None:
            return None
        self.returncode = code
        self._final_sample()
        return code

    def _final_sample(self) -> None:
        """进程结束后的最后一次采样。

        为什么必须有这一下：作业的内存上限会让分配直接失败，进程常常在
        看门狗下一个采样点之前就死于 MemoryError。只看轮询的话，"被内存上限
        按住"会被误报成"命令自己崩了"——两者对用户是完全不同的结论。
        作业对象在 CloseHandle 之前一直保留峰值统计，所以这里能补到真实峰值。
        """
        if os.name != "nt" or not self._job:
            return
        try:
            peak_memory, cpu_seconds, _ = _job_usage(self._job)
        except Exception:  # noqa: BLE001
            return
        self.peak_memory = max(self.peak_memory, peak_memory)
        self.cpu_seconds = max(self.cpu_seconds, cpu_seconds)
        trigger = int(self.memory_limit_bytes * float(
            getattr(config.settings, "sandbox_memory_kill_ratio", 0.9) or 0.9))
        if trigger > 0 and self.peak_memory >= trigger:
            self.memory_ceiling_hit = True

    def wait(self, timeout: float | None = None) -> int:
        deadline = None if timeout is None else time.time() + max(0.0, timeout)
        while True:
            code = self.poll()
            if code is not None:
                return code
            if deadline is not None and time.time() >= deadline:
                raise subprocess.TimeoutExpired("sandbox", timeout)
            time.sleep(0.02)

    # -- 控制 ---------------------------------------------------------------
    def terminate(self) -> None:
        self.kill()

    def kill(self) -> None:
        if self.poll() is not None:
            return
        _win_terminate_job(self._job, self._handle)
        self.returncode = self.poll()

    def close(self) -> None:
        _win_close(self._job, self._handle)


# --------------------------------------------------------------------------- Windows 实现

if os.name == "nt":  # pragma: no cover - 平台分支，逻辑由单测在 Windows 上覆盖
    import ctypes
    from ctypes import wintypes

    _kernel32 = ctypes.WinDLL("kernel32", use_last_error=True)
    _advapi32 = ctypes.WinDLL("advapi32", use_last_error=True)

    _JOB_OBJECT_LIMIT_PROCESS_MEMORY = 0x0100
    _JOB_OBJECT_LIMIT_JOB_MEMORY = 0x0200
    _JOB_OBJECT_LIMIT_ACTIVE_PROCESS = 0x0008
    _JOB_OBJECT_LIMIT_KILL_ON_JOB_CLOSE = 0x2000
    _JOB_OBJECT_EXTENDED_LIMIT_INFORMATION = 9
    _JOB_OBJECT_BASIC_ACCOUNTING_INFORMATION = 1
    _JOB_OBJECT_CPU_RATE_CONTROL_INFORMATION = 15
    _CPU_RATE_CONTROL_ENABLE = 0x1
    _CPU_RATE_CONTROL_HARD_CAP = 0x4

    _CREATE_SUSPENDED = 0x00000004
    _CREATE_UNICODE_ENVIRONMENT = 0x00000400
    _CREATE_NO_WINDOW = 0x08000000
    _STARTF_USESTDHANDLES = 0x00000100
    _STILL_ACTIVE = 259
    _GENERIC_WRITE = 0x40000000
    _FILE_SHARE_WRITE = 0x00000002
    _FILE_SHARE_READ = 0x00000001
    _OPEN_ALWAYS = 4
    _FILE_ATTRIBUTE_NORMAL = 0x80
    _TOKEN_ALL_ACCESS = 0xF01FF
    _DISABLE_MAX_PRIVILEGE = 0x0001
    _LUA_TOKEN = 0x0004
    _INFINITE = 0xFFFFFFFF

    class _IO_COUNTERS(ctypes.Structure):
        _fields_ = [("ReadOperationCount", ctypes.c_ulonglong),
                    ("WriteOperationCount", ctypes.c_ulonglong),
                    ("OtherOperationCount", ctypes.c_ulonglong),
                    ("ReadTransferCount", ctypes.c_ulonglong),
                    ("WriteTransferCount", ctypes.c_ulonglong),
                    ("OtherTransferCount", ctypes.c_ulonglong)]

    class _BASIC_LIMIT(ctypes.Structure):
        _fields_ = [("PerProcessUserTimeLimit", ctypes.c_longlong),
                    ("PerJobUserTimeLimit", ctypes.c_longlong),
                    ("LimitFlags", ctypes.c_uint32),
                    ("MinimumWorkingSetSize", ctypes.c_size_t),
                    ("MaximumWorkingSetSize", ctypes.c_size_t),
                    ("ActiveProcessLimit", ctypes.c_uint32),
                    ("Affinity", ctypes.c_size_t),
                    ("PriorityClass", ctypes.c_uint32),
                    ("SchedulingClass", ctypes.c_uint32)]

    class _EXTENDED_LIMIT(ctypes.Structure):
        _fields_ = [("BasicLimitInformation", _BASIC_LIMIT),
                    ("IoInfo", _IO_COUNTERS),
                    ("ProcessMemoryLimit", ctypes.c_size_t),
                    ("JobMemoryLimit", ctypes.c_size_t),
                    ("PeakProcessMemoryUsed", ctypes.c_size_t),
                    ("PeakJobMemoryUsed", ctypes.c_size_t)]

    class _BASIC_ACCOUNTING(ctypes.Structure):
        _fields_ = [("TotalUserTime", ctypes.c_longlong),
                    ("TotalKernelTime", ctypes.c_longlong),
                    ("ThisPeriodTotalUserTime", ctypes.c_longlong),
                    ("ThisPeriodTotalKernelTime", ctypes.c_longlong),
                    ("TotalPageFaultCount", ctypes.c_uint32),
                    ("TotalProcesses", ctypes.c_uint32),
                    ("ActiveProcesses", ctypes.c_uint32),
                    ("TotalTerminatedProcesses", ctypes.c_uint32)]

    class _CPU_RATE(ctypes.Structure):
        _fields_ = [("ControlFlags", ctypes.c_uint32), ("CpuRate", ctypes.c_uint32)]

    class _SECURITY_ATTRIBUTES(ctypes.Structure):
        _fields_ = [("nLength", ctypes.c_uint32),
                    ("lpSecurityDescriptor", ctypes.c_void_p),
                    ("bInheritHandle", ctypes.c_int)]

    class _STARTUPINFO(ctypes.Structure):
        _fields_ = [("cb", ctypes.c_uint32),
                    ("lpReserved", ctypes.c_wchar_p), ("lpDesktop", ctypes.c_wchar_p),
                    ("lpTitle", ctypes.c_wchar_p),
                    ("dwX", ctypes.c_uint32), ("dwY", ctypes.c_uint32),
                    ("dwXSize", ctypes.c_uint32), ("dwYSize", ctypes.c_uint32),
                    ("dwXCountChars", ctypes.c_uint32), ("dwYCountChars", ctypes.c_uint32),
                    ("dwFillAttribute", ctypes.c_uint32), ("dwFlags", ctypes.c_uint32),
                    ("wShowWindow", ctypes.c_uint16), ("cbReserved2", ctypes.c_uint16),
                    ("lpReserved2", ctypes.c_void_p),
                    ("hStdInput", ctypes.c_void_p), ("hStdOutput", ctypes.c_void_p),
                    ("hStdError", ctypes.c_void_p)]

    class _PROCESS_INFORMATION(ctypes.Structure):
        _fields_ = [("hProcess", ctypes.c_void_p), ("hThread", ctypes.c_void_p),
                    ("dwProcessId", ctypes.c_uint32), ("dwThreadId", ctypes.c_uint32)]

    _kernel32.CreateJobObjectW.restype = ctypes.c_void_p
    _kernel32.CreateFileW.restype = ctypes.c_void_p
    _kernel32.GetCurrentProcess.restype = ctypes.c_void_p
    _advapi32.CreateProcessAsUserW.argtypes = [
        ctypes.c_void_p, ctypes.c_wchar_p, ctypes.c_wchar_p,
        ctypes.c_void_p, ctypes.c_void_p, ctypes.c_int, ctypes.c_uint32,
        ctypes.c_void_p, ctypes.c_wchar_p,
        ctypes.POINTER(_STARTUPINFO), ctypes.POINTER(_PROCESS_INFORMATION)]
    _advapi32.CreateProcessAsUserW.restype = ctypes.c_int

    def _job_create(limits: Limits) -> int:
        job = _kernel32.CreateJobObjectW(None, None)
        if not job:
            raise SandboxUnavailable(f"CreateJobObject 失败：{ctypes.get_last_error()}")
        info = _EXTENDED_LIMIT()
        flags = _JOB_OBJECT_LIMIT_ACTIVE_PROCESS
        if limits.memory_bytes > 0:
            flags |= _JOB_OBJECT_LIMIT_PROCESS_MEMORY | _JOB_OBJECT_LIMIT_JOB_MEMORY
            info.ProcessMemoryLimit = limits.memory_bytes
            info.JobMemoryLimit = limits.memory_bytes
        if limits.max_processes > 0:
            info.BasicLimitInformation.ActiveProcessLimit = limits.max_processes
        if bool(getattr(config.settings, "sandbox_kill_on_close", True)):
            flags |= _JOB_OBJECT_LIMIT_KILL_ON_JOB_CLOSE
        info.BasicLimitInformation.LimitFlags = flags
        if not _kernel32.SetInformationJobObject(ctypes.c_void_p(job),
                                                 _JOB_OBJECT_EXTENDED_LIMIT_INFORMATION,
                                                 ctypes.byref(info), ctypes.sizeof(info)):
            error = ctypes.get_last_error()
            _kernel32.CloseHandle(ctypes.c_void_p(job))
            raise SandboxUnavailable(f"SetInformationJobObject 失败：{error}")
        if limits.cpu_rate_pct > 0:
            # 硬上限：超过就限速（不是杀），防止单条命令把 CPU 吃满
            rate = _CPU_RATE()
            rate.ControlFlags = _CPU_RATE_CONTROL_ENABLE | _CPU_RATE_CONTROL_HARD_CAP
            rate.CpuRate = max(1, min(100, limits.cpu_rate_pct)) * 100
            _kernel32.SetInformationJobObject(ctypes.c_void_p(job),
                                              _JOB_OBJECT_CPU_RATE_CONTROL_INFORMATION,
                                              ctypes.byref(rate), ctypes.sizeof(rate))
        return job

    def _restricted_token() -> Any:
        handle = ctypes.c_void_p()
        if not _advapi32.OpenProcessToken(ctypes.c_void_p(_kernel32.GetCurrentProcess()),
                                          _TOKEN_ALL_ACCESS, ctypes.byref(handle)):
            return None
        restricted = ctypes.c_void_p()
        ok = _advapi32.CreateRestrictedToken(handle, _DISABLE_MAX_PRIVILEGE | _LUA_TOKEN,
                                             0, None, 0, None, 0, None, ctypes.byref(restricted))
        _kernel32.CloseHandle(handle)
        return restricted if ok else None

    def _environment_block(env: dict[str, str]) -> ctypes.Array:
        text = "".join(f"{k}={v}\0" for k, v in env.items() if v is not None) + "\0"
        return ctypes.create_unicode_buffer(text, len(text))

    def _spawn_windows(command: str, cwd: Path, log_path: Path, limits: Limits,
                       env: dict[str, str]) -> SandboxedProcess:
        job = _job_create(limits)
        attributes = _SECURITY_ATTRIBUTES()
        attributes.nLength = ctypes.sizeof(_SECURITY_ATTRIBUTES)
        attributes.bInheritHandle = 1
        log_handle = _kernel32.CreateFileW(str(log_path), _GENERIC_WRITE,
                                          _FILE_SHARE_WRITE | _FILE_SHARE_READ,
                                          ctypes.byref(attributes), _OPEN_ALWAYS,
                                          _FILE_ATTRIBUTE_NORMAL, None)
        if not log_handle:
            _kernel32.CloseHandle(ctypes.c_void_p(job))
            raise SandboxUnavailable(f"创建日志句柄失败：{ctypes.get_last_error()}")

        startup = _STARTUPINFO()
        startup.cb = ctypes.sizeof(_STARTUPINFO)
        startup.dwFlags = _STARTF_USESTDHANDLES
        startup.hStdOutput = log_handle
        startup.hStdError = log_handle
        process_info = _PROCESS_INFORMATION()

        comspec = env.get("COMSPEC") or shutil.which("cmd.exe") or "cmd.exe"
        # 与 subprocess(shell=True) 同款拼法：/d 跳过 AutoRun，/s 让外层引号被剥掉
        buffer = ctypes.create_unicode_buffer(f'{comspec} /d /s /c "{command}"')
        env_block = _environment_block(env)
        flags = _CREATE_SUSPENDED | _CREATE_UNICODE_ENVIRONMENT | _CREATE_NO_WINDOW

        token = _restricted_token() if limits.drop_privileges else None
        created = False
        if token is not None:
            created = bool(_advapi32.CreateProcessAsUserW(
                token, None, buffer, None, None, True, flags, env_block, str(cwd),
                ctypes.byref(startup), ctypes.byref(process_info)))
            if not created:
                # 降权失败不算致命：记下来，用继承令牌继续（作业与看门狗仍然生效）
                token = None
        if not created:
            created = bool(_kernel32.CreateProcessW(
                None, buffer, None, None, True, flags, env_block, str(cwd),
                ctypes.byref(startup), ctypes.byref(process_info)))
        _kernel32.CloseHandle(ctypes.c_void_p(log_handle))
        if not created:
            error = ctypes.get_last_error()
            _kernel32.CloseHandle(ctypes.c_void_p(job))
            raise SandboxUnavailable(f"创建沙箱进程失败：{error}")

        process = SandboxedProcess(process_info.dwProcessId, job=job,
                                   handle=process_info.hProcess, thread=process_info.hThread,
                                   memory_limit_bytes=limits.memory_bytes)
        process.token_mode = "restricted" if token is not None else "inherited"
        if not _kernel32.AssignProcessToJobObject(ctypes.c_void_p(job),
                                                  ctypes.c_void_p(process_info.hProcess)):
            error = ctypes.get_last_error()
            _kernel32.TerminateProcess(ctypes.c_void_p(process_info.hProcess), 1)
            process.close()
            raise SandboxUnavailable(f"AssignProcessToJobObject 失败：{error}")
        _kernel32.ResumeThread(ctypes.c_void_p(process_info.hThread))
        _kernel32.CloseHandle(ctypes.c_void_p(process_info.hThread))
        process._thread = None
        _start_watchdog(process, limits)
        return process

    def _win_wait(handle: Any, timeout_ms: int) -> int | None:
        result = _kernel32.WaitForSingleObject(ctypes.c_void_p(handle), timeout_ms)
        if result == 0x00000102:  # WAIT_TIMEOUT
            return None
        code = wintypes.DWORD()
        if not _kernel32.GetExitCodeProcess(ctypes.c_void_p(handle), ctypes.byref(code)):
            return None
        if code.value == _STILL_ACTIVE:
            return None
        return int(code.value)

    def _win_terminate_job(job: Any, handle: Any) -> None:
        if job:
            _kernel32.TerminateJobObject(ctypes.c_void_p(job), 1)
        elif handle:
            _kernel32.TerminateProcess(ctypes.c_void_p(handle), 1)

    def _win_close(job: Any, handle: Any) -> None:
        for item in (handle, job):
            if item:
                _kernel32.CloseHandle(ctypes.c_void_p(item))

    def _job_usage(job: Any) -> tuple[int, float, int]:
        """(峰值作业内存字节, 累计 CPU 秒, 活跃进程数)。"""
        info = _EXTENDED_LIMIT()
        returned = ctypes.c_uint32()
        if not _kernel32.QueryInformationJobObject(ctypes.c_void_p(job),
                                                   _JOB_OBJECT_EXTENDED_LIMIT_INFORMATION,
                                                   ctypes.byref(info), ctypes.sizeof(info),
                                                   ctypes.byref(returned)):
            return 0, 0.0, 0
        accounting = _BASIC_ACCOUNTING()
        _kernel32.QueryInformationJobObject(ctypes.c_void_p(job),
                                           _JOB_OBJECT_BASIC_ACCOUNTING_INFORMATION,
                                           ctypes.byref(accounting), ctypes.sizeof(accounting),
                                           ctypes.byref(returned))
        cpu_seconds = (accounting.TotalUserTime + accounting.TotalKernelTime) / 10_000_000
        return int(info.PeakJobMemoryUsed), cpu_seconds, int(accounting.ActiveProcesses)

    def _start_watchdog(process: SandboxedProcess, limits: Limits) -> None:
        if limits.memory_bytes <= 0 and limits.cpu_seconds <= 0:
            return
        interval = max(0.05, int(getattr(config.settings, "sandbox_watch_interval_ms", 250)) / 1000)

        def loop() -> None:
            while process.poll() is None:
                try:
                    peak_memory, cpu_seconds, _ = _job_usage(process._job)
                except Exception:  # noqa: BLE001 - 查询失败不该杀进程
                    return
                process.peak_memory = max(process.peak_memory, peak_memory)
                process.cpu_seconds = max(process.cpu_seconds, cpu_seconds)
                if limits.memory_trigger_bytes > 0 and peak_memory >= limits.memory_trigger_bytes:
                    # 作业的内存上限只能让分配失败，峰值"顶到"上限说明已经被按住；
                    # 进程若还赖着不走（反复重试分配），这里负责真的终止它
                    process.memory_ceiling_hit = True
                    process.kill_reason = (f"内存超过预算 {limits.memory_mb} MB"
                                           f"（峰值 {peak_memory // (1024 * 1024)} MB，"
                                           f"触发阈值 {limits.memory_trigger_bytes // (1024 * 1024)} MB）")
                elif limits.cpu_seconds > 0 and cpu_seconds > limits.cpu_seconds:
                    process.kill_reason = (f"CPU 时间超过 {limits.cpu_seconds:.0f}s"
                                           f"（累计 {cpu_seconds:.1f}s）")
                if process.kill_reason:
                    logger.warning("沙箱终止进程：pid=%s 原因=%s（峰值 %s MB，CPU %.1fs）",
                                   process.pid, process.kill_reason,
                                   peak_memory // (1024 * 1024), cpu_seconds)
                    _win_terminate_job(process._job, process._handle)
                    process.returncode = process.poll()
                    return
                time.sleep(interval)

        thread = threading.Thread(target=loop, name=f"sandbox-watch-{process.pid}", daemon=True)
        thread.start()
        logger.debug("沙箱看门狗已启动：pid=%s 内存上限=%sMB CPU预算=%ss",
                     process.pid, limits.memory_mb, limits.cpu_seconds)

else:  # pragma: no cover - POSIX 兜底
    def _spawn_posix(command: str, cwd: Path, log_path: Path, limits: Limits,
                     env: dict[str, str]) -> SandboxedProcess:
        import resource

        def apply_limits() -> None:
            os.setsid()
            if limits.memory_bytes > 0:
                resource.setrlimit(resource.RLIMIT_AS, (limits.memory_bytes, limits.memory_bytes))
            if limits.cpu_seconds > 0:
                seconds = int(limits.cpu_seconds)
                resource.setrlimit(resource.RLIMIT_CPU, (seconds, seconds + 1))
            if limits.max_processes > 0:
                resource.setrlimit(resource.RLIMIT_NPROC, (limits.max_processes, limits.max_processes))

        with open(log_path, "ab", buffering=0) as handle:
            child = subprocess.Popen(["/bin/sh", "-c", command], cwd=str(cwd), env=env,
                                     stdout=handle, stderr=subprocess.STDOUT,
                                     stdin=subprocess.DEVNULL, preexec_fn=apply_limits)
        wrapper = SandboxedProcess(child.pid)
        wrapper._handle = child  # type: ignore[attr-defined]
        wrapper.token_mode = "posix-rlimit"

        def poll() -> int | None:
            return child.poll()

        wrapper.poll = poll  # type: ignore[assignment]
        return wrapper


# --------------------------------------------------------------------------- 对外入口

def spawn(command: str, *, cwd: str | os.PathLike[str] | None, log_path: Path,
          target: str = "bash", env: dict[str, str] | None = None) -> SandboxedProcess:
    """在沙箱里启动一条命令（输出写 ``log_path``），返回可 wait/kill 的进程对象。"""
    limits = limits_for(target)
    workdir = resolve_cwd(cwd)
    child_env = build_env(target, env)
    log_path.parent.mkdir(parents=True, exist_ok=True)
    log_path.touch(exist_ok=True)
    if os.name == "nt":
        process = _spawn_windows(command, workdir, log_path, limits, child_env)
    else:
        process = _spawn_posix(command, workdir, log_path, limits, child_env)
    logger.info("沙箱启动：pid=%s target=%s token=%s 内存=%sMB CPU=%ss 进程数=%s",
                process.pid, target, process.token_mode,
                limits.memory_mb, limits.cpu_seconds, limits.max_processes)
    return process


def terminate(process: Any) -> None:
    """统一终止入口：沙箱进程走作业终止，普通 Popen 走原有逻辑。"""
    if isinstance(process, SandboxedProcess):
        process.kill()
        return
    if os.name == "nt":
        try:
            subprocess.run(["taskkill", "/F", "/T", "/PID", str(process.pid)],
                           capture_output=True, timeout=10)
        except (OSError, subprocess.SubprocessError):
            pass
    for stop in (process.terminate, process.kill):
        if process.poll() is not None:
            return
        try:
            stop()
        except OSError:
            return


def kill_reason(process: Any) -> str:
    return getattr(process, "kill_reason", "") or ""


def memory_ceiling_hit(process: Any) -> bool:
    """是否触到过内存上限（进程可能已经因 MemoryError 自行退出）。"""
    return bool(getattr(process, "memory_ceiling_hit", False))


def token_mode(process: Any) -> str:
    return getattr(process, "token_mode", "inherited")


class JobAttachment:
    """把"已经启动的进程"挂进作业（MCP 场景：进程由 asyncio 创建）。

    与 :func:`spawn` 的差别只在时序：这里已经没有"先挂起"的机会，所以有极短的
    窗口期。MCP 服务不会在毫秒级吃满内存，这个窗口可以接受；bash 走的是
    挂起→入作业→恢复的严格路径。
    """

    def __init__(self, job: Any, pid: int):
        self.job = job
        self.pid = pid
        self._closed = False

    def terminate(self) -> None:
        if self._closed:
            return
        _win_terminate_job(self.job, None)

    def close(self) -> None:
        if self._closed:
            return
        self._closed = True
        _win_close(self.job, None)


def attach(pid: int, target: str = "mcp") -> JobAttachment | None:
    """把运行中的进程挂进作业；平台不支持或失败时返回 None（不影响主流程）。"""
    if os.name != "nt" or not enabled():
        return None
    limits = limits_for(target)
    try:
        job = _job_create(limits)
        access = 0x0200 | 0x0001 | 0x0400 | 0x1000  # SET_QUOTA|TERMINATE|QUERY_INFORMATION|SET_INFORMATION
        handle = _kernel32.OpenProcess(access, False, int(pid))
        if not handle:
            _kernel32.CloseHandle(ctypes.c_void_p(job))
            return None
        ok = _kernel32.AssignProcessToJobObject(ctypes.c_void_p(job), ctypes.c_void_p(handle))
        _kernel32.CloseHandle(ctypes.c_void_p(handle))
        if not ok:
            _kernel32.CloseHandle(ctypes.c_void_p(job))
            return None
        return JobAttachment(job, int(pid))
    except Exception:  # noqa: BLE001 - 附加失败只是"少一层保护"
        return None


def python_executable() -> str:
    """当前解释器（单测与内部脚本用，避免写死路径）。"""
    return sys.executable
