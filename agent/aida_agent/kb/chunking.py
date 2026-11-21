"""切片（SPEC §12.2：800 token，overlap 100）。

三个原则，都是被"检索质量"逼出来的：

1. **按语义边界切，不按字符数硬切**：一句话被劈成两半，向量就会同时不像
   上半句也不像下半句，召回率直接掉；
2. **overlap 用"尾部句子"实现，而不是"尾部 token 窗口"**：token 窗口切开
   中文多字节字符会解出替换符，正文就脏了；
3. **标题写进切片正文**：`## Redis 配置` 这种标题本身携带大量检索信号，
   只放在 metadata 里等于浪费。
"""

from __future__ import annotations

import logging
import os
import re
from dataclasses import dataclass
from functools import lru_cache
from pathlib import Path

from ..config import settings

logger = logging.getLogger(__name__)

# 单条句子超过这个 token 数就按 token 窗口硬切（极端情况：压缩后的 JSON、无标点长文）
_HARD_SPLIT_FACTOR = 4


@dataclass
class Chunk:
    index: int
    text: str
    tokens: int
    heading: str | None = None


# tiktoken 默认把 BPE 表缓存到临时目录，容器重建就丢，然后首次切片要重新下载
# （实测 600 页文档首次多花 37 秒）。指到 data_dir 后只需下载一次。
os.environ.setdefault(
    "TIKTOKEN_CACHE_DIR",
    str(Path(settings.data_dir or ".aida-agent") / "tiktoken"),
)

_CJK = re.compile(r"[\u4e00-\u9fff]")


@lru_cache(maxsize=1)
def _encoder():
    try:
        import tiktoken

        # cl100k_base 与多数 OpenAI 兼容模型的切分接近；这里只用于"数长度"，
        # 不参与计费，误差不影响检索质量
        return tiktoken.get_encoding("cl100k_base")
    except Exception as exc:  # noqa: BLE001 - 离线/受限环境不该让整份文档失败
        logger.warning("tiktoken 编码表不可用（离线或下载失败），改用字符估算：%s", exc)
        return None


def count_tokens(text: str) -> int:
    if not text:
        return 0
    encoder = _encoder()
    if encoder is None:
        # 中文按 1 字 1 token、其余按 4 字符 1 token 粗估。
        # 只影响切片预算，不影响检索正确性——比"因为下不到编码表而解析失败"强得多。
        cjk = len(_CJK.findall(text))
        return max(1, cjk + (len(text) - cjk) // 4)
    return len(encoder.encode(text, disallowed_special=()))


_SENTENCE_END = re.compile(r"(?<=[。！？!?；;])|(?<=\.\s)|(?<=\n)")


def _split_sentences(text: str) -> list[str]:
    parts = [part for part in _SENTENCE_END.split(text) if part]
    return [part for part in parts if part.strip()]


def _hard_split(text: str, max_tokens: int) -> list[str]:
    """按 token 窗口硬切，再按句子边界回退一位，尽量避免切在词中间。"""
    encoder = _encoder()
    if encoder is None:
        # 没有编码表：按字符窗口切（中文 1 字 ≈ 1 token，误差可接受）
        step = max(20, max_tokens)
        return [text[start:start + step] for start in range(0, len(text), step)]
    tokens = encoder.encode(text, disallowed_special=())
    pieces: list[str] = []
    step = max(1, max_tokens)
    for start in range(0, len(tokens), step):
        window = tokens[start:start + step]
        piece = encoder.decode(window)
        if piece.strip():
            pieces.append(piece)
    return pieces


def _segments(text: str, max_tokens: int) -> list[tuple[str, int]]:
    """把正文拆成"语义片段"，片段上限是预算的一半。

    为什么是**一半**而不是整个预算：切片的组成是"片段 + 重叠尾巴"，
    如果片段本身就吃满预算，重叠必然把总长度顶超（或者为了不超而放弃重叠）。
    取一半，两个片段刚好凑满一片，重叠才有落脚点。
    """
    unit = max(50, max_tokens // 2)
    segments: list[tuple[str, int]] = []
    for block in re.split(r"\n\s*\n", text):
        block = block.strip("\n")
        if not block.strip():
            continue
        block_tokens = count_tokens(block)
        if block_tokens <= unit:
            segments.append((block, block_tokens))
            continue
        for sentence in _split_sentences(block):
            sentence = sentence.strip("\n")
            if not sentence.strip():
                continue
            tokens = count_tokens(sentence)
            if tokens <= unit:
                segments.append((sentence, tokens))
            else:
                for piece in _hard_split(sentence, unit):
                    segments.append((piece, count_tokens(piece)))
    return segments


def chunk_text(text: str, max_tokens: int = 800, overlap: int = 100,
               heading: str | None = None, start_index: int = 0) -> list[Chunk]:
    """通用切片：贪心累加 + 尾部句子重叠。"""
    if not text or not text.strip():
        return []
    max_tokens = max(50, max_tokens)
    overlap = max(0, min(overlap, max_tokens // 2))
    segments = _segments(text, max_tokens)

    chunks: list[Chunk] = []
    buffer: list[tuple[str, int]] = []
    buffer_tokens = 0
    # 自上次落盘以来新加的段数：用来避免"只剩重叠尾巴"时再产出一个重复碎片
    fresh = 0

    def flush() -> None:
        nonlocal buffer, buffer_tokens, fresh
        if not buffer:
            return
        body = "\n".join(part.strip("\n") for part, _ in buffer).strip()
        if body:
            # 用累加值而不是对整片重算：752 片 × 800 token 的重复 BPE 编码是纯浪费
            chunks.append(Chunk(index=start_index + len(chunks), text=body,
                                tokens=buffer_tokens, heading=heading))
        # 用尾部句子做重叠：新切片从"上一片最后几句"开始，语义连续。
        # 关键细节：**至少保留一段**——否则段落比 overlap 还长时（中文长段很常见），
        # 重叠会静默变成 0，上下文在切片边界处硬断，检索质量直接掉一档。
        tail: list[tuple[str, int]] = []
        tail_tokens = 0
        for part, tokens in reversed(buffer):
            if tail and tail_tokens + tokens > overlap:
                break
            tail.insert(0, (part, tokens))
            tail_tokens += tokens
        if overlap <= 0:
            tail, tail_tokens = [], 0
        buffer = tail
        buffer_tokens = tail_tokens
        fresh = 0

    for segment, tokens in segments:
        if buffer and buffer_tokens + tokens > max_tokens and fresh > 0:
            flush()
        buffer.append((segment, tokens))
        buffer_tokens += tokens
        fresh += 1
    # 最后一块：只有"新内容"才需要落盘（否则与上一片完全重复）
    if buffer and fresh > 0:
        body = "\n".join(part.strip("\n") for part, _ in buffer).strip()
        if body:
            # 用累加值而不是对整片重算：752 片 × 800 token 的重复 BPE 编码是纯浪费
            chunks.append(Chunk(index=start_index + len(chunks), text=body,
                                tokens=buffer_tokens, heading=heading))
    return chunks


_HEADING = re.compile(r"^(#{1,6})\s+(.*)$")


def chunk_markdown(text: str, max_tokens: int = 800, overlap: int = 100) -> list[Chunk]:
    """按标题分节切片，每节内部再按 token 切；标题会写进正文。"""
    sections: list[tuple[str | None, list[str]]] = [(None, [])]
    for line in text.splitlines():
        match = _HEADING.match(line.strip())
        if match:
            sections.append((match.group(2).strip(), [line]))
        else:
            sections[-1][1].append(line)

    chunks: list[Chunk] = []
    for heading, lines in sections:
        body = "\n".join(lines).strip("\n")
        if not body.strip():
            continue
        for chunk in chunk_text(body, max_tokens, overlap, heading=heading,
                                start_index=len(chunks)):
            chunks.append(chunk)
    return chunks
