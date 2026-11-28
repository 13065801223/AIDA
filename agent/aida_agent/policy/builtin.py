"""内置分级规则（Python 只读副本）。

SPEC §8.4：**Java 是判定权威**，本文件只是同一套规则在 agent 侧的只读副本，
用途有两个，都不构成"放行"：

1. ``floor_deny()``——执行前的硬拒绝兜底。即使 Java 回了 ALLOW，只要命中这里
   的灾难性模式（格式化、注册表、删系统目录、关机），agent 也拒绝执行。
   方向只能是**收紧**，任何情况下不得用它把 Java 的判定放宽。
2. ``estimate_level()``——UI 预估。给 ``tool.start`` 事件一个初始级别，
   避免卡片在 Java 判定回来之前空着。

分级口径与 Java 侧 ``BuiltinRules`` 一致：**只拦不可逆操作，其余放行**。
白名单模式在实践中站不住（命令空间是开放的，永远补不完），结果是"什么都要点批准"。
"""

from __future__ import annotations

import os
import re
from pathlib import Path

ALLOW = "ALLOW"
CONFIRM = "CONFIRM"
DENY = "DENY"

ORDER = {ALLOW: 0, CONFIRM: 1, DENY: 2}

# -- 硬拒绝（子串匹配，大小写不敏感；宁可误杀，模型可换说法）------------------
HARD_DENY_PATTERNS: tuple[str, ...] = (
    "rm -rf /", "mkfs", "dd if=", "> /dev/sda",
    "format ", "format.com", "format c:", "format d:",
    "shutdown", "logoff", "reboot",
    "stop-computer", "restart-computer",
    "reg add", "reg delete", "reg import", "reg load",
    "reg restore", "reg unload",
    "bcdedit", "diskpart", "vssadmin delete", "cipher /w",
    "set-mppreference", "suspend-bitlocker",
)

# 系统目录标记：删除类命令指向这些位置时直接硬拒绝
SYSTEM_DIR_MARKERS: tuple[str, ...] = (
    "c:\\windows", "%systemroot%", "c:\\program files",
    "c:\\program files (x86)", "system32", "c:\\users\\all users",
)

# 删除 / 移动 / 重命名（不可逆，必须问）
DESTRUCTIVE_WORD = re.compile(
    r"(?i)(?:^|[;&|]\s*)(?:del|erase|rd|rmdir|rm|ren|rename|move|mv|"
    r"remove-item|move-item|rename-item)(?=\s|$|[;&|])"
)

# find . -delete / -exec rm 这类"藏起来的删除"
DELETE_FLAG = re.compile(r"(?i)(?:^|\s)-(?:delete|exec|execdir|ok|okdir)\b")

# git 里会丢东西的子命令
GIT_DESTRUCTIVE = re.compile(
    r"(?i)\bgit\s+(?:branch\s+-[dD]|tag\s+-d|stash\s+(?:drop|clear)|clean\b)"
)

KILL_WORD = re.compile(r"(?i)\b(?:taskkill|kill|taskkill\.exe|stop-process|pskill)\b")

# 只认首字母大写的规范 cmdlet 写法；否则 git branch new-branch 里的
# new-branch 会被当成 New-* 误判成管理操作（真实踩过）
POWERSHELL_ADMIN_VERB = re.compile(
    r"(?<![A-Za-z])(?:Set|New|Remove|Stop|Restart|Invoke|Disable|Enable|"
    r"Clear|Reset|Uninstall|Install|Write|Out|Rename|Move)-[A-Za-z]+"
)

# 名字像管理动词、实际只读/只输出的 cmdlet（与 Java BuiltinRules 同步）。
# 模型为了 UTF-8 把命令包成 powershell -Command "...; Set-Location <repo>; git log"，
# Set-Location/Write-Output/Out-String 会命中上面的管理动词，导致每条只读命令都弹审批。
POWERSHELL_READONLY_CMDLET = re.compile(
    r"(?<![A-Za-z])(?:Set-Location|Write-Output|Write-Host|Write-Verbose|"
    r"Write-Warning|Write-Debug|Write-Information|Write-Progress|Write-Error|"
    r"Out-String|Out-Host|Out-Null|Out-GridView|Out-Default|Start-Sleep)"
    r"(?![A-Za-z])"
)

# 2>&1 里的 & 会把命令切碎，分段前先剔掉
STREAM_MERGE = re.compile(r"\d?>&\d")

# 常见只读命令：**只用于生成更可读的原因**，不参与放行判定
READ_ONLY: frozenset[str] = frozenset({
    "dir", "ls", "ll", "la", "tree", "cd", "chdir", "pwd", "type", "cat",
    "more", "head", "tail", "wc", "stat", "file", "du", "df", "where",
    "which", "findstr", "grep", "rg", "egrep", "fgrep", "sort", "uniq",
    "cut", "tr", "diff", "fc", "cmp", "jq",
    "tasklist", "netstat", "ipconfig", "systeminfo", "whoami", "hostname",
    "ver", "vol", "arp", "ping", "nslookup", "tracert", "pathping", "echo",
})

# 各工具的固定级别；未列出的走 classify_* / 保守默认 CONFIRM
TOOL_POLICY: dict[str, tuple[str, str]] = {
    "read_file": (ALLOW, "读取文件"),
    "glob": (ALLOW, "查找文件"),
    "list_dir": (ALLOW, "列出目录"),
    "clipboard_get": (ALLOW, "读取剪贴板"),
    "clipboard_set": (ALLOW, "写剪贴板（瞬时可逆）"),
    "open_app": (ALLOW, "打开应用"),
    "close_app": (CONFIRM, "结束进程"),
    "system_info": (ALLOW, "查询系统信息"),
    # M2
    "todo_write": (ALLOW, "会话内任务清单（只改 agent 状态）"),
    "bash_output": (ALLOW, "读取后台命令输出"),
    "browser_open": (ALLOW, "打开网页"),
    "browser_goto": (ALLOW, "网页跳转"),
    "browser_extract": (ALLOW, "读取网页正文"),
    "browser_screenshot": (ALLOW, "网页截图"),
    "browser_close": (ALLOW, "关闭浏览器"),
    "browser_click": (CONFIRM, "点击网页元素（可能触发提交/下单/发送）"),
    "browser_fill": (CONFIRM, "填写网页表单（可能包含账号密码）"),
    # M5
    "load_skill": (ALLOW, "读取技能说明（只读）"),
}

# MCP 工具（mcp__<server>__<tool>）在 agent 侧只做 UI 预估：一律 CONFIRM。
# 真正的 deny 表与白名单在 Java（McpToolPolicy），这里放宽就等于绕过判定。
MCP_PREFIX = "mcp__"


def _system_dirs() -> list[Path]:
    names = ("SystemRoot", "ProgramFiles", "ProgramFiles(x86)", "ProgramW6432")
    dirs: list[Path] = []
    for name in names:
        raw = os.environ.get(name)
        if raw:
            try:
                dirs.append(Path(raw))
            except (OSError, ValueError):
                continue
    return dirs


def is_system_dir(path: Path) -> bool:
    try:
        resolved = path.resolve()
    except OSError:
        return True
    return any(resolved == marker or marker in resolved.parents for marker in _system_dirs())


def _segments(command: str) -> list[str]:
    return [seg.strip() for seg in re.split(r"[;&|]+", command) if seg.strip()]


def _tokenize(segment: str) -> list[str]:
    tokens: list[str] = []
    current: list[str] = []
    quote = ""
    for ch in segment:
        if quote:
            if ch == quote:
                quote = ""
            else:
                current.append(ch)
            continue
        if ch in "\"'":
            quote = ch
            continue
        if ch.isspace():
            if current:
                tokens.append("".join(current))
                current = []
            continue
        current.append(ch)
    if current:
        tokens.append("".join(current))
    return tokens


def _base_name(token: str) -> str:
    text = token.replace("\\", "/").rsplit("/", 1)[-1].lower()
    return text[:-4] if text.endswith(".exe") else text


def classify_bash(command: str) -> tuple[str, str]:
    """bash 分级：只拦不可逆操作，其余放行。顺序与 Java 侧一致。"""
    if not isinstance(command, str) or not command.strip():
        return DENY, "空命令"

    normalized = STREAM_MERGE.sub("", command)
    lowered = normalized.lower()
    # 判定副本：只读 cmdlet 抹成 echo，避免 Set-Location 被当成管理操作。
    # 原始 normalized 仍用于 heads（说明执行了什么）。
    scan = POWERSHELL_READONLY_CMDLET.sub("echo", normalized)

    for pattern in HARD_DENY_PATTERNS:
        if pattern in lowered:
            return DENY, f"命令包含硬拒绝模式 '{pattern}'"

    if DESTRUCTIVE_WORD.search(scan):
        if any(marker in lowered for marker in SYSTEM_DIR_MARKERS):
            return DENY, "删除/移动类命令指向系统目录"
        return CONFIRM, "删除/移动/重命名操作（不可逆）"

    if DELETE_FLAG.search(scan):
        return CONFIRM, "命令带 -delete/-exec 参数，会删除文件或执行命令"

    if GIT_DESTRUCTIVE.search(scan):
        return CONFIRM, "git 删除类操作（丢分支/标签/未跟踪文件）"

    if KILL_WORD.search(scan):
        return CONFIRM, "结束进程操作"

    if POWERSHELL_ADMIN_VERB.search(scan):
        return CONFIRM, "PowerShell 管理操作（会改系统状态）"

    heads: list[str] = []
    read_only_only = True
    for segment in _segments(normalized):
        tokens = _tokenize(segment)
        if not tokens:
            continue
        head = _base_name(tokens[0])
        if head not in heads:
            heads.append(head)
        read_only_only = read_only_only and head in READ_ONLY

    if not heads:
        return ALLOW, "常规命令"
    prefix = "只读命令：" if read_only_only else "常规命令："
    return ALLOW, prefix + "、".join(heads)


def classify_write_path(path_str: str) -> tuple[str, str]:
    """写文件：只有系统目录才问，其它直接放行。"""
    from . import home

    try:
        raw = str(path_str or "")
        if not raw.strip():
            return DENY, "空路径"
        path = Path(os.path.expandvars(raw.strip().strip('"')))
        if not path.is_absolute():
            path = home() / path
        path = path.resolve()
    except (OSError, ValueError, RuntimeError):
        return DENY, f"无法解析路径：{path_str}"

    if is_system_dir(path):
        return CONFIRM, "写入系统目录（Windows / Program Files）"
    if path.parent == path:
        return CONFIRM, "写入磁盘根目录"
    if path == home() or home() in path.parents:
        return ALLOW, "写入用户目录内"
    return ALLOW, "写入普通路径"


def estimate_level(tool_name: str, tool_input: dict | None) -> tuple[str, str]:
    """UI 预估级别（不用于放行）。"""
    data = tool_input or {}
    if tool_name == "bash":
        return classify_bash(str(data.get("command", "")))
    if tool_name in ("write_file", "edit_file"):
        return classify_write_path(str(data.get("path", "")))
    if tool_name.startswith(MCP_PREFIX):
        # 外部工具我们不知道它做什么；预估按最保守的 CONFIRM，等 Java 给结论
        return CONFIRM, "外部 MCP 工具（默认需确认）"
    return TOOL_POLICY.get(tool_name, (CONFIRM, f"未归档工具 {tool_name}"))


def floor_deny(tool_name: str, tool_input: dict | None) -> str | None:
    """执行前硬拒绝兜底：返回原因表示拒绝，None 表示无异议。

    只对 DENY 结论生效——Java 说 ALLOW 而这里说 CONFIRM 时不干预（避免两边
    规则微小差异导致正常操作被卡），但一旦这里判 DENY 就一定不执行。
    """
    level, reason = estimate_level(tool_name, tool_input)
    return reason if level == DENY else None
