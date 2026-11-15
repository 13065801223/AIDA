"""只读规则副本单测（与 Java PermissionEngine 的用例逐条对齐）。

这些断言是"两侧规则一致"的可执行证据：Java 侧
``PermissionEngineTest`` 用同一批命令与期望级别。
"""

from __future__ import annotations

import pytest

from aida_agent.policy import ALLOW, CONFIRM, DENY, classify_bash, floor_deny

# (命令, 期望级别) —— 与后端 PermissionEngineTest 保持一致
CASES = [
    ("dir", ALLOW),
    ("cd Desktop", ALLOW),
    ("whoami", ALLOW),
    ("git status", ALLOW),
    ("git log --oneline -5", ALLOW),
    ("ipconfig /all", ALLOW),
    ("powershell -NoProfile -Command \"Get-Process\"", ALLOW),
    ("copy a.txt b.txt", ALLOW),
    ("move Desktop/a.txt D:\\backup", CONFIRM),
    ("del Desktop\\a.txt", CONFIRM),
    ("rmdir build", CONFIRM),
    ("taskkill /IM notepad.exe", CONFIRM),
    ("powershell -NoProfile -Command \"Set-ItemProperty x y z\"", CONFIRM),
    ("python script.py", ALLOW),
    ("echo hi > out.txt", ALLOW),
    ("", DENY),
    ("shutdown /s /t 0", DENY),
    ("format c:", DENY),
    ("reg add HKLM\\Software /v x /d y", DENY),
    ("mkfs.ext4 /dev/sda", DENY),
    ("diskpart", DENY),
    ("del C:\\Windows\\System32\\drivers\\etc\\hosts", DENY),
    # 带参数 / 带管道的常用只读命令：旧正则（尾部字符集不含空格）全判 CONFIRM
    ("tasklist | findstr /i notepad", ALLOW),
    ("dir /b src", ALLOW),
    ("ls -la", ALLOW),
    ("cat package.json", ALLOW),
    ("grep -rn TODO src", ALLOW),
    ("netstat -ano", ALLOW),
    ("find . -name pom.xml", ALLOW),
    ("dir 2>&1", ALLOW),
    ("dir > list.txt", ALLOW),
    # 守卫必须拦住危险参数与写操作
    ("find . -name x -delete", CONFIRM),
    ("rm -rf node_modules", CONFIRM),
    ("git clean -fd", CONFIRM),
    ("mkdir build", ALLOW),
    ("sed -i s/a/b/g app.txt", ALLOW),
    ("git branch -D feature", CONFIRM),
    ("git branch new-branch", ALLOW),
    ("git push origin main", ALLOW),
    ("git remote add origin https://x", ALLOW),
    ("npm run build", ALLOW),
    ("pip install requests", ALLOW),
    ("python -m pytest", ALLOW),
    ("curl https://example.com", ALLOW),
    # 只读子命令照旧放行
    ("git diff --stat", ALLOW),
    ("git branch", ALLOW),
    ("git remote -v", ALLOW),
    ("npm list --depth=0", ALLOW),
    ("pip list", ALLOW),
    ("docker ps -a", ALLOW),
    ("java -version", ALLOW),
    ("node --version", ALLOW),
]


@pytest.mark.parametrize("command,expected", CASES)
def test_classify_bash(command: str, expected: str):
    level, reason = classify_bash(command)
    assert level == expected, f"{command!r} → {level}（{reason}）"
    assert reason


def test_floor_deny_only_blocks_deny():
    assert floor_deny("bash", {"command": "shutdown /s"}) is not None
    # CONFIRM 不属于"推翻 Java 判定"的范围，返回 None
    assert floor_deny("bash", {"command": "del a.txt"}) is None
    assert floor_deny("list_dir", {"path": "."}) is None


def test_unknown_tool_estimates_confirm():
    from aida_agent.policy import estimate_level

    level, reason = estimate_level("some_new_tool", {})
    assert level == CONFIRM
    assert "some_new_tool" in reason
