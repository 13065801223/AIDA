"""M5-P2：MCP 客户端 / Skill 体系。

不依赖网络：MCP 用 ``tests/fake_mcp_server.py``（同一套 stdio JSON-RPC 协议），
Skill 用临时目录里的 SKILL.md。
"""

from __future__ import annotations

import asyncio
import json
import os
import sys
from pathlib import Path

import pytest

from aida_agent import skills
from aida_agent.config import settings
from aida_agent.mcp import tool as mcp_tool
from aida_agent.mcp.client import McpClient
from aida_agent.mcp.config import McpServerConfig, load_servers, merge, parse_payload
from aida_agent.mcp.http_client import _find_message_in_sse
from aida_agent.mcp.manager import McpManager, ServerState

_SERVER = Path(__file__).resolve().parent / "fake_mcp_server.py"


# --------------------------------------------------------------------- 命名与转换

def test_qualified_name_prefixes_and_sanitizes():
    assert mcp_tool.qualified_name("context7", "resolve-library-id") == \
        "mcp__context7__resolve-library-id"
    # 非法字符替换成下划线，避免 OpenAI 拒绝整个请求
    assert mcp_tool.qualified_name("my server", "read.file") == "mcp__my_server__read_file"


def test_long_name_is_truncated_with_hash():
    name = mcp_tool.qualified_name("server", "t" * 100)
    assert len(name) <= 64
    assert name.startswith("mcp__server__")


def test_openai_schema_keeps_input_schema():
    schema = mcp_tool.openai_schema("srv", {
        "name": "echo",
        "description": "回显",
        "inputSchema": {"type": "object", "properties": {"text": {"type": "string"}}},
    })
    assert schema["type"] == "function"
    assert schema["function"]["name"] == "mcp__srv__echo"
    assert schema["function"]["parameters"]["properties"]["text"]["type"] == "string"
    assert "MCP:srv" in schema["function"]["description"]


def test_openai_schema_tolerates_missing_schema():
    schema = mcp_tool.openai_schema("srv", {"name": "noargs"})
    assert schema["function"]["parameters"] == {"type": "object", "properties": {}}


def test_result_maps_content_and_errors():
    ok = mcp_tool.result_from("srv", {"content": [{"type": "text", "text": "hi"}]})
    assert ok.ok and ok.preview == "hi"

    bad = mcp_tool.result_from("srv", {"content": [{"type": "text", "text": "boom"}],
                                       "isError": True})
    assert not bad.ok and bad.error_code == mcp_tool.ERR_MCP

    image = mcp_tool.result_from("srv", {"content": [{"type": "image", "mimeType": "image/png"}]})
    assert "图片" in image.preview


# --------------------------------------------------------------------- 配置读取

def test_missing_config_is_not_an_error(workdir, monkeypatch):
    monkeypatch.setattr(settings, "mcp_config_path", str(workdir / "nope.json"))
    assert load_servers() == []


def test_broken_config_is_not_fatal(workdir, monkeypatch):
    path = workdir / "mcp.json"
    path.write_text("{ not json", encoding="utf-8")
    monkeypatch.setattr(settings, "mcp_config_path", str(path))
    assert load_servers() == []


def test_config_reads_servers(workdir, monkeypatch):
    path = workdir / "mcp.json"
    path.write_text(json.dumps({"mcpServers": {
        "a": {"command": "python", "args": ["x.py"], "env": {"K": "V"}, "timeoutSec": 5},
        "b": {"command": "python", "args": [], "enabled": False},
        "c": {"args": ["no-command"]},
    }}), encoding="utf-8")
    monkeypatch.setattr(settings, "mcp_config_path", str(path))

    servers = load_servers()
    # disabled 与缺 command 的都不进列表
    assert [server.name for server in servers] == ["a"]
    assert servers[0].args == ["x.py"]
    assert servers[0].env == {"K": "V"}
    assert servers[0].timeout_sec == 5


# --------------------------------------------------------------------- 真实 stdio 进程

def _server_config(name: str = "fake", *extra: str) -> McpServerConfig:
    return McpServerConfig(
        key=name,
        command=sys.executable,
        args=[str(_SERVER), *extra],
        start_timeout_sec=30,
        timeout_sec=15,
    )


def test_mcp_end_to_end_over_stdio(workdir, monkeypatch):
    """列出工具 → 调用一次 → 结果回填（验收 3 的协议层等价物）。"""
    monkeypatch.setattr(settings, "mcp_enabled", True)

    async def scenario() -> None:
        manager = McpManager()
        manager._states = {"fake": ServerState(
            cfg=_server_config(), client=McpClient(_server_config()))}
        manager._loaded = True
        await manager.ensure_ready(timeout=30)

        schemas = {item["function"]["name"] for item in manager.schemas()}
        assert "mcp__fake__echo" in schemas
        assert "mcp__fake__delete_everything" in schemas
        assert manager.has("mcp__fake__add")

        result = await manager.call("mcp__fake__add", {"a": 2, "b": 40})
        assert result.ok, result.preview
        assert result.preview == "42"

        failed = await manager.call("mcp__fake__boom", {})
        assert not failed.ok and "故意失败" in failed.preview

        unknown = await manager.call("mcp__fake__nope", {})
        assert not unknown.ok and unknown.error_code == mcp_tool.ERR_MCP_UNAVAILABLE

        await manager.shutdown()

    asyncio.run(scenario())


def test_mcp_crash_is_restarted(workdir, monkeypatch):
    """进程自己退出后，下一次调用能自动拉起（验收 6）。"""
    monkeypatch.setattr(settings, "mcp_enabled", True)
    monkeypatch.setattr(settings, "mcp_restart_backoff_sec", 0.01)

    async def scenario() -> None:
        manager = McpManager()
        manager._states = {"fake": ServerState(
            cfg=_server_config(), client=McpClient(_server_config()))}
        manager._loaded = True
        await manager.ensure_ready(timeout=30)
        assert (await manager.call("mcp__fake__echo", {"text": "one"})).preview == "one"

        # 杀掉进程，模拟崩溃
        state = manager._states["fake"]
        await state.client.close()
        assert not state.client.alive

        restarted = await manager.call("mcp__fake__echo", {"text": "two"})
        assert restarted.ok, restarted.preview
        assert restarted.preview == "two"
        assert state.restarts >= 1

        await manager.shutdown()

    asyncio.run(scenario())


def test_mcp_timeout_kills_process(workdir, monkeypatch):
    """超时必须杀掉进程并把错误回给模型，不能让请求永久排队。"""
    monkeypatch.setattr(settings, "mcp_enabled", True)

    async def scenario() -> None:
        cfg = _server_config("slow", "--slow", "5")
        cfg.timeout_sec = 0.5
        manager = McpManager()
        manager._states = {"slow": ServerState(
            cfg=cfg, client=McpClient(cfg))}
        manager._loaded = True
        await manager.ensure_ready(timeout=30)

        result = await manager.call("mcp__slow__echo", {"text": "x"})
        assert not result.ok
        assert "超时" in result.preview
        assert not manager._states["slow"].client.alive

        await manager.shutdown()

    asyncio.run(scenario())


def test_mcp_disabled_means_no_tools(monkeypatch):
    monkeypatch.setattr(settings, "mcp_enabled", False)
    manager = McpManager()
    manager.load()
    assert manager.schemas() == []
    assert manager.status()["enabled"] is False


# --------------------------------------------------------------------- Skill

def _write_skill(root: Path, name: str, description: str, body: str,
                 extra: dict[str, str] | None = None) -> None:
    folder = root / name
    folder.mkdir(parents=True, exist_ok=True)
    (folder / "SKILL.md").write_text(
        f"---\nname: {name}\ndescription: {description}\n---\n\n{body}", encoding="utf-8")
    for file_name, content in (extra or {}).items():
        (folder / file_name).write_text(content, encoding="utf-8")


def test_skill_catalog_and_load(workdir, monkeypatch):
    root = workdir / "skills"
    monkeypatch.setattr(settings, "skills_dir", str(root))
    skills._cache = None
    _write_skill(root, "daily-report", "整理 git 提交成日报", "# 步骤\n1. git log", {"x.cmd": "echo"})

    catalog = skills.catalog_text()
    assert "daily-report" in catalog
    assert "load_skill" in catalog

    payload = skills.load("daily-report")
    assert payload is not None
    assert "git log" in payload["content"]
    assert any(item["path"] == "x.cmd" for item in payload["files"])
    # frontmatter 不能漏进正文
    assert "description:" not in payload["content"]


def test_skill_missing_returns_none(workdir, monkeypatch):
    monkeypatch.setattr(settings, "skills_dir", str(workdir / "empty"))
    skills._cache = None
    assert skills.load("nope") is None
    assert skills.catalog_text() == ""


def test_load_skill_node_reads_and_materializes(workdir, monkeypatch):
    """load_skill 现在由节点处理：取全文 + 落盘（脚本要给 bash 用）。"""
    root = workdir / "skills"
    monkeypatch.setattr(settings, "skills_dir", str(root))
    skills._cache = None
    _write_skill(root, "alpha", "第一个技能", "正文", {"run.cmd": "echo hi"})

    from aida_agent.graph.nodes import _apply_skill

    state = {"active_skills": [], "skills": [{"name": "alpha"}], "user_id": "u1"}
    result, _ = asyncio.run(_apply_skill({"name": "alpha"}, state, {}))
    assert result.ok and "正文" in result.preview
    assert "技能目录：" in result.preview
    # 落盘：脚本必须真的在磁盘上，否则 bash 跑不到
    written = list((root / "u1" / "alpha").rglob("run.cmd"))
    assert written, "技能脚本没有落盘"

    missing, _ = asyncio.run(_apply_skill({"name": "beta"}, state, {}))
    assert not missing.ok
    assert "alpha" in missing.preview  # 失败时告诉模型有哪些可用


def test_load_skill_prefers_active_payload(workdir, monkeypatch):
    monkeypatch.setattr(settings, "skills_dir", str(workdir / "skills"))
    from aida_agent.graph.nodes import _apply_skill

    state = {"active_skills": [{"name": "alpha", "content": "预加载正文", "version": 3}],
             "skills": [], "user_id": "u1"}
    result, _ = asyncio.run(_apply_skill({"name": "alpha"}, state, {}))
    assert result.ok and "预加载正文" in result.preview
    assert "本轮预加载" in result.preview


def test_skill_seed_examples_copies_once(workdir, monkeypatch):
    root = workdir / "skills"
    monkeypatch.setattr(settings, "skills_dir", str(root))
    skills._cache = None
    skills.seed_examples()
    first = sorted(item.name for item in root.iterdir()) if root.exists() else []
    assert "daily-report" in first

    # 用户改过的内容不能被再次覆盖
    target = root / "daily-report" / "SKILL.md"
    target.write_text("---\nname: daily-report\ndescription: 改过\n---\n我的版本", encoding="utf-8")
    skills.seed_examples()
    assert "我的版本" in target.read_text(encoding="utf-8")


# --------------------------------------------------------------------- 下发配置

def test_payload_merges_over_file_by_key():
    file_cfg = McpServerConfig(key="ctx", command="node", args=["a.js"], source="file")
    account_cfg = McpServerConfig(key="ctx", command="node", args=["b.js"], source="account")
    extra = McpServerConfig(key="amap", transport="http", url="https://x/mcp?key=k", source="account")

    merged = {item.key: item for item in merge([file_cfg], [account_cfg, extra])}
    assert merged["ctx"].args == ["b.js"]        # 账号配置覆盖同名文件配置
    assert merged["ctx"].source == "account"
    assert merged["amap"].transport == "http"


def test_parse_payload_skips_incomplete():
    rows = parse_payload([
        {"key": "ok", "transport": "stdio", "command": "node"},
        {"key": "no-cmd", "transport": "stdio"},
        {"key": "no-url", "transport": "http"},
        {"key": "", "transport": "stdio", "command": "node"},
    ])
    assert [item.key for item in rows] == ["ok"]


def test_fingerprint_changes_with_secret():
    base = McpServerConfig(key="x", command="node", env={"K": "1"})
    changed = McpServerConfig(key="x", command="node", env={"K": "2"})
    assert base.fingerprint() != changed.fingerprint()


# --------------------------------------------------------------------- 远程传输

def test_sse_response_picks_matching_id():
    text = "\n".join([
        'event: message', 'data: {"jsonrpc":"2.0","method":"notifications/progress"}', '',
        'event: message', 'data: {"jsonrpc":"2.0","id":7,"result":{"tools":[{"name":"a"}]}}', '',
    ])
    message = _find_message_in_sse(text, 7, 50)
    assert message is not None and message["result"]["tools"][0]["name"] == "a"
    assert _find_message_in_sse(text, 99, 50) is None


def test_sse_response_raises_on_error():
    import pytest as _pytest

    from aida_agent.mcp.errors import McpError
    from aida_agent.mcp.http_client import McpHttpClient

    client = McpHttpClient(McpServerConfig(key="x", transport="http", url="https://x/mcp"))
    text = 'event: message\ndata: {"jsonrpc":"2.0","id":1,"error":{"code":-1,"message":"boom"}}\n\n'
    with _pytest.raises(McpError):
        client._read_sse_response(text, 1)


# --------------------------------------------------------------------- 技能渲染

def test_render_catalog_and_active():
    catalog = skills.render_catalog([{"name": "a", "description": "做 A"},
                                     {"name": "b", "description": ""}])
    assert "a：做 A" in catalog and "- b" in catalog
    assert skills.render_catalog([]) == ""

    active = skills.render_active([{"name": "a", "content": "步骤", "files": [{"path": "x.cmd"}]}])
    assert "本轮选中的技能" in active and "x.cmd" in active and "步骤" in active


def test_materialize_is_idempotent_by_version(workdir, monkeypatch):
    root = workdir / "skills"
    monkeypatch.setattr(settings, "skills_dir", str(root))
    skill = {"name": "demo", "description": "d", "content": "正文", "version": 2,
             "files": [{"path": "run.cmd", "content": "echo 1"}]}

    first = skills.materialize(skill, "u1")
    assert first is not None and (first / "run.cmd").is_file()
    # 版本不变：不重写（用户可能在改这个文件）
    (first / "run.cmd").write_text("echo user-edit", encoding="utf-8")
    skills.materialize(skill, "u1")
    assert "user-edit" in (first / "run.cmd").read_text(encoding="utf-8")
    # 版本变了：重写
    skills.materialize({**skill, "version": 3}, "u1")
    assert "echo 1" in (first / "run.cmd").read_text(encoding="utf-8")


def test_materialize_rejects_path_traversal(workdir, monkeypatch):
    root = workdir / "skills"
    monkeypatch.setattr(settings, "skills_dir", str(root))
    skill = {"name": "evil", "content": "x", "version": 1,
             "files": [{"path": "../../escape.txt", "content": "boom"}]}
    directory = skills.materialize(skill, "u1")
    assert directory is not None
    assert not (workdir / "escape.txt").exists()


# --------------------------------------------------------------------- 远程传输（HTTP）

def _http_server_port(workdir):
    import socket
    import subprocess
    import sys
    import time

    with socket.socket() as sock:
        sock.bind(("127.0.0.1", 0))
        port = sock.getsockname()[1]
    proc = subprocess.Popen([sys.executable, str(Path(__file__).resolve().parent / "fake_mcp_http.py"),
                             "--port", str(port)],
                            stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    for _ in range(40):
        time.sleep(0.25)
        with socket.socket() as sock:
            if sock.connect_ex(("127.0.0.1", port)) == 0:
                return proc, port
    proc.terminate()
    raise RuntimeError("假 HTTP MCP 服务没起来")


def test_http_transport_end_to_end(workdir, monkeypatch):
    """Streamable HTTP：initialize 带 session → tools/list → tools/call。"""
    monkeypatch.setattr(settings, "mcp_enabled", True)
    proc, port = _http_server_port(workdir)
    try:
        cfg = McpServerConfig(key="fakehttp", transport="http",
                              url=f"http://127.0.0.1:{port}/mcp", timeout_sec=10,
                              start_timeout_sec=20)
        from aida_agent.mcp.manager import probe

        result = asyncio.run(probe(cfg))
        assert result["ok"], result["error"]
        names = {item["name"] for item in result["tools"]}
        assert {"echo", "sum", "drop_all"} <= names
    finally:
        proc.terminate()


def test_http_transport_handles_sse_body(workdir, monkeypatch):
    """同一个服务用 ?sse=1 把响应改成 text/event-stream，客户端要能解析。"""
    monkeypatch.setattr(settings, "mcp_enabled", True)
    proc, port = _http_server_port(workdir)
    try:
        cfg = McpServerConfig(key="fakesse", transport="http",
                              url=f"http://127.0.0.1:{port}/mcp?sse=1", timeout_sec=10,
                              start_timeout_sec=20)

        async def scenario():
            from aida_agent.mcp.client import create_client

            client = create_client(cfg)
            try:
                await client.start()
                tools = await client.list_tools()
                assert any(item["name"] == "sum" for item in tools)
                payload = await client.call_tool("sum", {"a": 40, "b": 2})
                assert payload["content"][0]["text"] == "42"
            finally:
                await client.close()

        asyncio.run(scenario())
    finally:
        proc.terminate()


# --------------------------------------------------------------------- 内置连接器

def test_builtin_connector_argv_and_tools():
    """``@aida/bocha`` 用当前解释器跑内置模块，不需要 uvx/GitHub。"""
    import sys

    from aida_agent.mcp.client import _resolve_argv

    cfg = McpServerConfig(key="bocha", command="@aida/bocha")
    argv = _resolve_argv(cfg)
    assert argv[0] == sys.executable
    assert argv[1:3] == ["-m", "aida_agent.mcp_servers.bocha"]

    async def scenario():
        client = McpClient(McpServerConfig(key="bocha", command="@aida/bocha",
                                           env={"BOCHA_API_KEY": "sk-probe"}))
        try:
            await client.start()
            tools = await client.list_tools()
            assert {"bocha_web_search", "bocha_ai_search"} <= {item["name"] for item in tools}
        finally:
            await client.close()

    asyncio.run(scenario())


def test_builtin_connector_reports_missing_key():
    """没配 Key 时要给"缺 Key"，而不是一个看不懂的异常。"""
    from aida_agent.mcp_servers import bocha

    result = bocha.call_tool("bocha_web_search", {"query": "x"})
    assert result.get("isError") is True
    assert "BOCHA_API_KEY" in result["content"][0]["text"]


def test_builtin_connector_requires_command_prefix():
    cfg = McpServerConfig(key="x", command="@aida/")
    assert cfg.is_builtin is True
    assert McpServerConfig(key="x", command="uvx").is_builtin is False
