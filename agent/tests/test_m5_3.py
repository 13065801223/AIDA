"""M5-3 单测：沙箱边界、任务卡、压缩可观测、记忆淘汰的 pin 保护。

这一组测试的共同点：它们测的是"会不会放出一条没约束的命令 / 会不会把用户
钉住的东西删掉"，都属于**静默出错**——不测的话，出问题时没有报错，只有后果。
"""

from __future__ import annotations

import sys
import time
from pathlib import Path

import pytest

from aida_agent import compaction, config, sandbox, taskcard
from aida_agent.tools import bg, shell
from aida_agent.tools.result import ERR_SANDBOX


# --------------------------------------------------------------------- 夹具

@pytest.fixture()
def sandbox_env(workdir: Path, monkeypatch):
    """把沙箱目录指到测试目录，并给一组"小到能秒级触发"的限制。"""
    monkeypatch.setattr(config.settings, "data_dir", str(workdir / "data"))
    monkeypatch.setattr(config.settings, "sandbox_root", str(workdir / "data" / "sandbox"))
    monkeypatch.setattr(config.settings, "sandbox_mode", "light")
    monkeypatch.setattr(config.settings, "sandbox_fail_closed", True)
    monkeypatch.setattr(config.settings, "sandbox_bash_memory_mb", 96)
    monkeypatch.setattr(config.settings, "sandbox_bash_cpu_seconds", 2.0)
    monkeypatch.setattr(config.settings, "sandbox_cpu_rate_pct", 0)
    monkeypatch.setattr(config.settings, "sandbox_watch_interval_ms", 80)
    monkeypatch.setattr(config.settings, "workspace_root", str(workdir / "home"))
    (workdir / "home").mkdir(parents=True, exist_ok=True)
    return config.settings


def _write_script(workdir: Path, name: str, body: str) -> Path:
    path = workdir / "data" / "sandbox" / "work" / name
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(body, encoding="utf-8")
    return path


# --------------------------------------------------------------------- 沙箱：环境与目录

def test_env_is_sanitized(sandbox_env):
    env = sandbox.build_env("bash", {
        "PATH": "C:/Windows", "JAVA_HOME": "C:/jdk",
        "AIDA_INTERNAL_TOKEN": "leak", "OPENAI_API_KEY": "leak",
        "GITHUB_TOKEN": "leak", "SOME_SECRET": "leak", "TEMP": "C:/temp",
    })
    assert env["PATH"] == "C:/Windows"
    # 开发必需变量保留（砍掉会让 mvn/gradle 跑不起来）
    assert env["JAVA_HOME"] == "C:/jdk"
    # 密钥类变量一律不传
    assert "AIDA_INTERNAL_TOKEN" not in env
    assert "OPENAI_API_KEY" not in env
    assert "GITHUB_TOKEN" not in env
    assert "SOME_SECRET" not in env
    # 临时目录被圈进沙箱
    assert str(sandbox.sandbox_root()) in env["TEMP"]


def test_env_kept_for_mcp(sandbox_env):
    """MCP 要密钥才能工作，所以它不走环境脱敏（作业与内存限制仍然生效）。"""
    env = sandbox.build_env("mcp", {"AIDA_TEST_KEY": "keep"})
    assert env["AIDA_TEST_KEY"] == "keep"


def test_cwd_outside_allowed_roots_rejected(sandbox_env):
    with pytest.raises(sandbox.SandboxUnavailable):
        sandbox.resolve_cwd("C:/Windows")


def test_cwd_inside_home_allowed(sandbox_env, workdir: Path):
    home = (workdir / "home").resolve()
    assert sandbox.resolve_cwd(home) == home


# --------------------------------------------------------------------- 沙箱：资源限制

@pytest.mark.skipif(sys.platform != "win32", reason="Job Object 只在 Windows 上生效")
def test_memory_ceiling_kills_stubborn_process(sandbox_env, workdir: Path):
    """反复重试分配（吞掉 MemoryError）的进程必须被看门狗终止。

    只靠作业的内存上限是**不够**的：上限只让分配失败，进程可以一直赖着
    重试，把 CPU 吃满。所以"上限"与"看门狗"两件事都要测。
    """
    script = _write_script(workdir, "bomb.py", (
        "a = []\n"
        "while True:\n"
        "    try:\n"
        "        a.append(bytearray(8 * 1024 * 1024))\n"
        "    except MemoryError:\n"
        "        pass\n"))
    log = workdir / "data" / "sandbox" / "bomb.log"
    process = sandbox.spawn(f'"{sys.executable}" "{script}"', cwd=workdir / "home",
                            log_path=log, target="bash")
    started = time.time()
    code = process.wait(timeout=60)
    elapsed = time.time() - started

    assert code != 0
    assert sandbox.kill_reason(process), "应当记录终止原因（内存上限）"
    assert "内存" in sandbox.kill_reason(process)
    assert elapsed < 40, "看门狗应当在秒级终止，而不是等到超时"
    assert process.peak_memory >= 90 * 1024 * 1024


@pytest.mark.skipif(sys.platform != "win32", reason="Job Object 只在 Windows 上生效")
def test_cpu_budget_kills_spin(sandbox_env, workdir: Path):
    script = _write_script(workdir, "spin.py", "while True:\n    pass\n")
    log = workdir / "data" / "sandbox" / "spin.log"
    process = sandbox.spawn(f'"{sys.executable}" "{script}"', cwd=workdir / "home",
                            log_path=log, target="bash")
    started = time.time()
    code = process.wait(timeout=40)
    elapsed = time.time() - started

    assert code != 0
    assert "CPU" in sandbox.kill_reason(process)
    assert 1.0 <= elapsed <= 25.0


# --------------------------------------------------------------------- 沙箱：工具层行为

def test_bash_returns_sandbox_code_when_unavailable(sandbox_env, monkeypatch, workdir):
    """fail-closed：沙箱起不来就拒绝执行，绝不裸跑。"""
    def boom(*args, **kwargs):
        raise sandbox.SandboxUnavailable("测试注入：作业创建失败")

    monkeypatch.setattr(bg.sandbox, "spawn", boom)
    result = shell.run_bash("echo should-not-run")
    assert not result.ok
    assert result.error_code == ERR_SANDBOX
    assert "沙箱不可用" in result.preview


def test_bash_runs_and_reports_sandbox_meta(sandbox_env, workdir):
    result = shell.run_bash("echo sandbox-ok")
    assert result.ok, result.preview
    assert "sandbox-ok" in result.preview


def test_sandbox_off_keeps_old_behaviour(sandbox_env, monkeypatch):
    monkeypatch.setattr(config.settings, "sandbox_mode", "off")
    result = shell.run_bash("echo legacy-ok")
    assert result.ok, result.preview
    assert "legacy-ok" in result.preview


# --------------------------------------------------------------------- 任务卡

def test_taskcard_extracts_goal_and_constraints():
    card = taskcard.extract(
        "帮我把项目里的旧日志清掉\n"
        "不要动 D 盘的那个目录\n"
        "必须保留最近 7 天的记录\n"
        "输出用 UTF-8\n")
    assert card.goal.startswith("帮我把项目里的旧日志清掉")
    assert any("不要动" in item for item in card.constraints)
    assert any("必须保留" in item for item in card.constraints)
    # 没有约束标记的行不进来（"输出用 UTF-8" 不含标记词）
    assert all("UTF-8" not in item for item in card.constraints)


def test_taskcard_render_marks_not_compressible():
    card = taskcard.TaskCard(goal="整理日报", constraints=["不要改仓库"])
    text = card.render()
    assert "不可压缩" in text
    assert "整理日报" in text
    assert "不要改仓库" in text


def test_taskcard_ignores_attachment_placeholders():
    card = taskcard.extract("[图片 1：a.png] 请描述这张图\n不要改原图")
    assert "图片" not in card.goal
    assert card.constraints == ["不要改原图"]


# --------------------------------------------------------------------- 压缩可观测

def _filler(count: int, size: int = 400) -> list:
    from langchain_core.messages import AIMessage, HumanMessage
    messages = [HumanMessage(content="总目标：验证压缩")]
    for index in range(count):
        messages.append(AIMessage(content=f"第 {index} 段 " + "内容" * size))
    return messages


def test_shrink_report_reports_what_it_did():
    # 超过 snip 阈值（50 条）才会真的动历史；这里给 60 条，确保报告有内容
    result, report = compaction.shrink_before_call_report(_filler(60))
    assert report is not None
    assert report.before_messages == 61
    assert report.after_messages < report.before_messages
    assert report.tokens_after < report.tokens_before
    assert report.layer in (1, 2, 3)
    assert report.dropped_messages > 0


def test_shrink_report_is_none_when_nothing_to_do():
    _, report = compaction.shrink_before_call_report(_filler(2, size=2))
    assert report is None


def test_dropped_preview_limits_and_truncates():
    preview = compaction.dropped_preview(_filler(30), limit=5)
    assert len(preview) == 5
    assert all(set(item) == {"role", "preview"} for item in preview)
    assert all(len(item["preview"]) <= 121 for item in preview)


@pytest.mark.asyncio
async def test_compact_history_keeps_task_card(monkeypatch):
    async def fake_summary(llm, messages):
        return "总结：做了一些事"

    monkeypatch.setattr(compaction, "summarize_history", fake_summary)
    card = taskcard.TaskCard(goal="整理日报", constraints=["不要改仓库"])
    messages = await compaction.compact_history(
        None, _filler(5), "整理日报", task_card=card.render())

    assert len(messages) == 1
    content = messages[0].content
    assert "不可压缩" in content
    assert "不要改仓库" in content
    assert "总结：做了一些事" in content
