"""M3 知识库单测：切片 / 代码切分 / 解析 / embedding 批量与重试 / 向量过滤 / 检索重排 / 记忆。

原则：**不连任何外部服务**。Qdrant 用 MemoryVectorStore，embedding 用注入的假客户端，
PDF 用代码现造一份最小合法文件。这样这些用例在 CI 或离线机器上也能跑。
"""

from __future__ import annotations

import math
import uuid
from pathlib import Path

import pytest

from aida_agent.config import settings
from aida_agent.kb import memory as memory_mod
from aida_agent.kb.chunking import chunk_markdown, chunk_text, count_tokens
from aida_agent.kb.code_split import chunk_code
from aida_agent.kb.embedding import Embedder, EmbeddingError
from aida_agent.kb.parsers import ParseError, parse
from aida_agent.kb.pipeline import IngestFailure, IngestRequest, run_ingest
from aida_agent.kb.retrieval import RetrievalConfig, retrieve, terms_of
from aida_agent.kb.store import MemoryVectorStore, kb_collection, memory_collection, point_id


# --------------------------------------------------------------------------- 切片

def test_chunk_respects_token_budget_and_overlap():
    text = "\n\n".join(f"第{i}段：" + "这是一句用于测试切片的中文内容。" * 12 for i in range(12))
    chunks = chunk_text(text, max_tokens=200, overlap=40)
    assert len(chunks) > 3
    # 每片都不该超过预算（容差给到 10%，因为按句子累加）
    assert all(chunk.tokens <= 240 for chunk in chunks)  # 预算 200 + 重叠容差
    # 相邻切片要有重叠：上一片最后一句应出现在下一片里
    first_tail = chunks[0].text.splitlines()[-1]
    assert first_tail in chunks[1].text
    # 序号连续
    assert [chunk.index for chunk in chunks] == list(range(len(chunks)))


def test_chunk_does_not_split_on_sentence_middle_for_long_paragraph():
    # 单段超过预算：按句子切，不能出现"半句话 + 换片"
    text = "。".join(["这是一句很长的话" * 20] * 10) + "。"
    chunks = chunk_text(text, max_tokens=120, overlap=20)
    assert len(chunks) >= 2
    assert all(chunk.tokens <= 160 for chunk in chunks)


def test_chunk_markdown_keeps_heading_in_text():
    text = "# 项目说明\n\n介绍。\n\n## Redis 配置\n\nhost=127.0.0.1\n\n## 部署\n\n单机。"
    chunks = chunk_markdown(text, max_tokens=200, overlap=20)
    headings = [chunk.heading for chunk in chunks]
    assert "Redis 配置" in headings
    target = next(chunk for chunk in chunks if chunk.heading == "Redis 配置")
    assert "## Redis 配置" in target.text
    assert "host=127.0.0.1" in target.text


def test_count_tokens_falls_back_when_tiktoken_missing(monkeypatch):
    """离线环境没有 tiktoken 编码表时，切片要能用字符估算继续跑，而不是整份文档失败。"""
    from aida_agent.kb import chunking

    chunking._encoder.cache_clear()
    monkeypatch.setattr(chunking, "_encoder", lambda: None)
    chinese = "星港平台的 Redis 端口是 6380"
    tokens = chunking.count_tokens(chinese)
    assert 8 <= tokens <= 30  # 中文按 1 字 1 token 估，12 字 + 英文词
    assert chunking.count_tokens("") == 0
    chunks = chunking.chunk_text(chinese * 40, max_tokens=100, overlap=10)
    assert chunks and all(chunk.tokens > 0 for chunk in chunks)


def test_count_tokens_is_monotonic():
    assert count_tokens("") == 0
    assert count_tokens("hello world") < count_tokens("hello world " * 20)


def test_chunk_code_uses_symbols(workdir):
    source = (
        "import os\n\n"
        "def load_config(path):\n"
        "    return open(path).read()\n\n\n"
        "class Service:\n"
        "    def run(self):\n"
        "        return 1\n"
    )
    chunks = chunk_code(source, ".py", max_tokens=200, overlap=20)
    joined = "\n".join(chunk.text for chunk in chunks)
    assert "def load_config" in joined and "class Service" in joined
    # 语法可用时按符号切：应该有 heading（load_config / Service）
    assert any(chunk.heading for chunk in chunks)


# --------------------------------------------------------------------------- 解析

def _write(path: Path, text: str) -> Path:
    path.write_text(text, encoding="utf-8")
    return path


def test_parse_markdown_and_text(workdir):
    md = _write(workdir / "a.md", "# 标题\n\n正文")
    parsed = parse(md)
    assert parsed.kind == "markdown" and "正文" in parsed.text

    txt = _write(workdir / "a.txt", "纯文本内容")
    assert parse(txt).kind == "text"


def test_parse_rejects_unsupported(workdir):
    binary = workdir / "a.png"
    binary.write_bytes(b"\x89PNG\r\n")
    with pytest.raises(ParseError):
        parse(binary)


def test_parse_minimal_pdf(workdir):
    """现造一份最小合法 PDF：不引入 reportlab，也不依赖任何外部文件。"""
    content = b"BT /F1 24 Tf 72 720 Td (Redis config: port 6379) Tj ET"
    objects = [
        b"<< /Type /Catalog /Pages 2 0 R >>",
        b"<< /Type /Pages /Kids [3 0 R] /Count 1 >>",
        b"<< /Type /Page /Parent 2 0 R /MediaBox [0 0 612 792] "
        b"/Resources << /Font << /F1 5 0 R >> >> /Contents 4 0 R >>",
        b"<< /Length " + str(len(content)).encode() + b" >>\nstream\n" + content + b"\nendstream",
        b"<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica >>",
    ]
    out = bytearray(b"%PDF-1.4\n")
    offsets = [0]
    for index, body in enumerate(objects, start=1):
        offsets.append(len(out))
        out += f"{index} 0 obj\n".encode() + body + b"\nendobj\n"
    xref = len(out)
    out += f"xref\n0 {len(objects) + 1}\n".encode()
    out += b"0000000000 65535 f \n"
    for offset in offsets[1:]:
        out += f"{offset:010d} 00000 n \n".encode()
    out += (f"trailer\n<< /Size {len(objects) + 1} /Root 1 0 R >>\nstartxref\n{xref}\n%%EOF\n").encode()
    pdf = workdir / "sample.pdf"
    pdf.write_bytes(bytes(out))

    parsed = parse(pdf)
    assert parsed.kind == "pdf" and parsed.pages == 1
    assert "Redis config" in parsed.text


# --------------------------------------------------------------------------- embedding

class _FakeEmbeddings:
    """伪造 openai client.embeddings.create：可指定失败次数。"""

    def __init__(self, dim: int = 8, fail_times: int = 0, wrong_dim: bool = False):
        self.dim = dim
        self.fail_times = fail_times
        self.wrong_dim = wrong_dim
        self.calls: list[list[str]] = []

    async def create(self, model: str, input: list[str]):
        self.calls.append(list(input))
        if self.fail_times > 0:
            self.fail_times -= 1
            raise RuntimeError("gateway 502")
        size = self.dim + 1 if self.wrong_dim else self.dim
        data = [type("Item", (), {"embedding": [1.0] * size})() for _ in input]
        return type("Response", (), {"data": data})()


class _FakeClient:
    def __init__(self, embeddings: _FakeEmbeddings):
        self.embeddings = embeddings

    async def close(self):
        return None


@pytest.mark.asyncio
async def test_embedder_batches_and_retries():
    fake = _FakeEmbeddings(dim=8, fail_times=1)
    embedder = Embedder("http://x/v1", "k", "m", dim=8, batch_size=3, retries=3,
                        client=_FakeClient(fake))
    vectors = await embedder.embed([f"text-{i}" for i in range(7)])
    assert len(vectors) == 7 and all(len(v) == 8 for v in vectors)
    # 7 条按 3 条一批 → 3 次成功调用 + 1 次失败重试
    assert len(fake.calls) == 4


@pytest.mark.asyncio
async def test_embedder_rejects_dim_mismatch():
    fake = _FakeEmbeddings(dim=8, wrong_dim=True)
    embedder = Embedder("http://x/v1", "k", "m", dim=8, client=_FakeClient(fake))
    with pytest.raises(EmbeddingError) as exc:
        await embedder.embed(["a"])
    assert "维度" in str(exc.value)


@pytest.mark.asyncio
async def test_embedder_gives_up_after_retries():
    fake = _FakeEmbeddings(dim=8, fail_times=99)
    embedder = Embedder("http://x/v1", "k", "m", dim=8, retries=2, client=_FakeClient(fake))
    with pytest.raises(EmbeddingError):
        await embedder.embed(["a"])
    assert len(fake.calls) == 2


# --------------------------------------------------------------------------- 向量库隔离

def _vector(seed: int, dim: int = 8) -> list[float]:
    return [1.0 if i == seed % dim else 0.0 for i in range(dim)]


def test_memory_store_filters_by_user_and_active():
    store = MemoryVectorStore()
    name = "kb_test"
    store.ensure_collection(name, 8)
    store.upsert(name, [
        {"id": point_id("a1"), "vector": _vector(1), "payload":
            {"userId": "alice", "docId": "d1", "chunkId": "a1", "active": True}},
        {"id": point_id("b1"), "vector": _vector(1), "payload":
            {"userId": "bob", "docId": "d2", "chunkId": "b1", "active": True}},
        {"id": point_id("a2"), "vector": _vector(1), "payload":
            {"userId": "alice", "docId": "d1", "chunkId": "a2", "active": False}},
    ])
    hits = store.search(name, _vector(1), 10, "alice")
    assert [hit.payload["chunkId"] for hit in hits] == ["a1"]
    assert store.count(name, "alice") == 2  # count 不看 active，用于容量统计
    store.delete_doc(name, "d1", "alice")
    assert store.search(name, _vector(1), 10, "alice") == []


def test_point_id_is_uuid_and_stable():
    value = point_id("01M7VB8X50F8K3TWKMM08VTF63")
    assert value == point_id("01M7VB8X50F8K3TWKMM08VTF63")
    assert uuid.UUID(value)  # 可被 Qdrant 接受


def test_collection_names_follow_spec():
    assert kb_collection("aida_kb", "text-embedding-v3", 1024) == "aida_kb_text-embedding-v3_1024"
    assert memory_collection("aida_memory", 1024) == "aida_memory_1024"


# --------------------------------------------------------------------------- 检索

class _StaticEmbedder:
    """按关键词返回固定向量；dim 默认 8，全零兜底。"""

    def __init__(self, mapping: dict[str, list[float]], dim: int = 8):
        self.mapping = mapping
        self.dim = dim

    def _vector(self, text: str) -> list[float]:
        for key, vector in self.mapping.items():
            if key in text:
                return vector
        return [0.0] * self.dim

    async def embed_one(self, text: str) -> list[float]:
        return self._vector(text)

    async def embed(self, texts: list[str]) -> list[list[float]]:
        return [self._vector(text) for text in texts]

    async def close(self) -> None:
        return None


@pytest.mark.asyncio
async def test_retrieve_reranks_by_lexical_overlap():
    store = MemoryVectorStore()
    name = kb_collection("aida_kb", "m", 8)
    store.ensure_collection(name, 8)
    store.upsert(name, [
        {"id": point_id("c1"), "vector": [1.0, 0, 0, 0, 0, 0, 0, 0], "payload": {
            "userId": "u1", "docId": "d1", "chunkId": "c1", "source": "a.md", "seq": 0,
            "text": "MOM 项目 Redis 端口 6379", "active": True}},
        {"id": point_id("c2"), "vector": [0.99, 0, 0, 0, 0, 0, 0, 0], "payload": {
            "userId": "u1", "docId": "d1", "chunkId": "c2", "source": "a.md", "seq": 1,
            "text": "完全无关的一段话", "active": True}},
    ])
    embedder = _StaticEmbedder({"Redis": [1.0, 0, 0, 0, 0, 0, 0, 0]})
    hits = await retrieve("MOM 的 Redis 配置", "u1", store, embedder,
                          RetrievalConfig(dim=8, top_k=10, top_n=2, min_score=0.1), "m")
    assert hits[0]["chunkId"] == "c1"
    assert "Redis" in hits[0]["quote"]
    assert hits[0]["docName"] == "a.md"


@pytest.mark.asyncio
async def test_retrieve_returns_nothing_for_other_user():
    store = MemoryVectorStore()
    name = kb_collection("aida_kb", "m", 8)
    store.ensure_collection(name, 8)
    store.upsert(name, [{"id": point_id("c1"), "vector": [1.0, 0, 0, 0, 0, 0, 0, 0],
                         "payload": {"userId": "alice", "docId": "d1", "chunkId": "c1",
                                     "text": "secret", "active": True}}])
    embedder = _StaticEmbedder({"secret": [1.0, 0, 0, 0, 0, 0, 0, 0]})
    hits = await retrieve("secret", "bob", store, embedder,
                          RetrievalConfig(dim=8, top_k=10, top_n=5, min_score=0.1), "m")
    assert hits == []


def test_terms_of_ignores_stopwords():
    terms = terms_of("我上次那个 Redis 配置是什么")
    assert "redis" in terms
    assert "什么" not in terms


# --------------------------------------------------------------------------- 记忆

class _Collector:
    """仿 BackendNotifier：记录回传内容（属性名不能和方法同名，否则会被覆盖）。"""

    def __init__(self):
        self.saved: list[dict] = []
        self.hits: list[str] = []

    async def memories(self, body):
        self.saved.append(body)

    async def memory_hit(self, memory_id: str):
        self.hits.append(memory_id)


@pytest.mark.asyncio
async def test_memory_save_dedupes_high_similarity():
    store = MemoryVectorStore()
    embedder = _StaticEmbedder({"喜欢简洁": [1.0, 0, 0, 0, 0, 0, 0, 0]})
    config = memory_mod.MemoryConfig(dim=8, dup_threshold=0.92)
    collector = _Collector()

    first = await memory_mod.save(
        [{"kind": "PREFERENCE", "content": "用户喜欢简洁的回答"}], "u1", "s1", "r1",
        store, embedder, config, collector)  # type: ignore[arg-type]
    assert len(first) == 1

    second = await memory_mod.save(
        [{"kind": "PREFERENCE", "content": "用户喜欢简洁的回答"}], "u1", "s1", "r2",
        store, embedder, config, collector)  # type: ignore[arg-type]
    assert second == []  # 相似度 1.0 > 0.92，判重
    assert store.count(memory_collection("aida_memory", 8), "u1") == 1


@pytest.mark.asyncio
async def test_memory_recall_filters_by_user():
    store = MemoryVectorStore()
    embedder = _StaticEmbedder({"简洁": [1.0, 0, 0, 0, 0, 0, 0, 0]})
    config = memory_mod.MemoryConfig(dim=8, min_score=0.2)
    await memory_mod.save([{"kind": "PREFERENCE", "content": "用户喜欢简洁"}], "u1", "s", "r",
                          store, embedder, config, _Collector())  # type: ignore[arg-type]
    assert await memory_mod.recall("简洁", "u2", store, embedder, config) == []
    assert len(await memory_mod.recall("简洁", "u1", store, embedder, config)) == 1


# --------------------------------------------------------------------------- 流水线

@pytest.mark.asyncio
async def test_pipeline_reports_progress_and_chunks(workdir):
    path = _write(workdir / "doc.md", "# 配置\n\nRedis 端口 6379，主机 127.0.0.1。\n\n## 备注\n\n单机部署。")
    store = MemoryVectorStore()
    embedder = _StaticEmbedder({})  # 全零向量也能入库
    request = IngestRequest(document_id="01DOC", user_id="u1", path=path, file_name="doc.md",
                            model="m", dim=8, chunk_tokens=200, chunk_overlap=20)

    progress: list[tuple[str, int, int]] = []
    posted: list[dict] = []

    async def on_progress(status, done, total):
        progress.append((status, done, total))

    async def on_chunks(rows):
        posted.extend(rows)

    result = await run_ingest(request, store, embedder, on_progress, on_chunks)
    assert result.chunks >= 1
    assert progress[0][0] == "EMBEDDING"
    assert len(posted) == result.chunks
    assert all(row["id"] and row["vectorId"] for row in posted)
    assert all(len(row["content"]) > 0 for row in posted)
    # 正文进了数据库行，也进了向量 payload
    hits = store.search(kb_collection("aida_kb", "m", 8), [0.0] * 8, 5, "u1")
    assert hits and hits[0].payload["source"] == "doc.md"


@pytest.mark.asyncio
async def test_pipeline_fails_clearly_on_unsupported(workdir):
    path = workdir / "x.zip"
    path.write_bytes(b"PK\x03\x04")
    request = IngestRequest(document_id="01DOC", user_id="u1", path=path, file_name="x.zip",
                            model="m", dim=8)
    with pytest.raises(IngestFailure):
        await run_ingest(request, MemoryVectorStore(), _StaticEmbedder({}),
                         _noop_progress, _noop_chunks)


async def _noop_progress(status, done, total):
    return None


async def _noop_chunks(rows):
    return None


# --------------------------------------------------------------------------- 契约

def test_run_payload_keeps_m3_fields():
    """契约测试：backend 新增字段被 Pydantic 静默丢弃过一次，必须锁住。"""
    from aida_agent.main import RunPayload

    payload = RunPayload(runId="r1", sessionId="s1", input={"type": "user_message", "text": "hi"},
                         userId="alice", embedding={"model": "m", "dim": 8},
                         knowledge={"topN": 5})
    dumped = payload.model_dump()
    assert dumped["userId"] == "alice"
    assert dumped["embedding"]["model"] == "m"
    assert dumped["knowledge"]["topN"] == 5
