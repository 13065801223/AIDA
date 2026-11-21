"""文档解析：PDF / Word / Markdown / 纯文本 / 代码。

只做"把文件变成可切片的文本"这一件事，不碰向量、不碰数据库——
这样换一个解析库（比如 pypdf→pdfplumber）不会波及流水线。
"""

from __future__ import annotations

import logging
from dataclasses import dataclass, field
from pathlib import Path

from .code_split import LANGUAGE_BY_EXT

logger = logging.getLogger(__name__)

TEXT_EXTENSIONS = {
    ".md", ".markdown", ".txt", ".log", ".csv", ".tsv", ".json", ".yaml", ".yml",
    ".toml", ".ini", ".conf", ".properties", ".xml", ".html", ".htm", ".sql",
}

# 扫描件/图片 PDF 提取不到正文时的判定阈值。
# 不要设成"每页至少几十字"：一页只有一行标题的合法 PDF 会被误判成扫描件。
_MIN_PDF_CHARS = 10


class ParseError(Exception):
    """解析失败（内容层面，不是 IO 层面）。"""


@dataclass
class ParsedDoc:
    text: str
    kind: str            # markdown / pdf / docx / text / code
    pages: int = 0
    meta: dict = field(default_factory=dict)


def _read_text(path: Path) -> str:
    for encoding in ("utf-8-sig", "utf-8", "gb18030"):
        try:
            return path.read_text(encoding=encoding)
        except UnicodeDecodeError:
            continue
    # 最后兜底：不抛异常，带替换符读出来，至少能检索到部分内容
    return path.read_text(encoding="utf-8", errors="replace")


def _parse_pdf(path: Path) -> ParsedDoc:
    from pypdf import PdfReader

    reader = PdfReader(str(path))
    pages: list[str] = []
    for page in reader.pages:
        try:
            pages.append(page.extract_text() or "")
        except Exception as exc:  # noqa: BLE001 - 单页失败不该毁掉整份文档
            logger.warning("PDF 单页解析失败：page=%s err=%s", len(pages), exc)
            pages.append("")
    text = "\n\n".join(part.strip() for part in pages if part.strip())
    if len(text) < _MIN_PDF_CHARS:
        raise ParseError("PDF 中没有可提取的文本（可能是扫描件或纯图片，M3 不做 OCR）")
    return ParsedDoc(text=text, kind="pdf", pages=len(reader.pages),
                     meta={"title": (reader.metadata or {}).get("/Title") if reader.metadata else None})


def _parse_docx(path: Path) -> ParsedDoc:
    import docx

    document = docx.Document(str(path))
    lines: list[str] = []
    for paragraph in document.paragraphs:
        if paragraph.text and paragraph.text.strip():
            style = (paragraph.style.name or "").lower()
            if style.startswith("heading"):
                level = "".join(ch for ch in style if ch.isdigit()) or "1"
                lines.append("#" * min(6, max(1, int(level))) + " " + paragraph.text.strip())
            else:
                lines.append(paragraph.text.strip())
    for table in document.tables:
        for row in table.rows:
            cells = [cell.text.strip().replace("\n", " ") for cell in row.cells]
            if any(cells):
                lines.append(" | ".join(cells))
    text = "\n\n".join(lines)
    if not text.strip():
        raise ParseError("Word 文档没有可提取的文本")
    return ParsedDoc(text=text, kind="docx")


def parse(path: Path) -> ParsedDoc:
    """按扩展名分派。未知扩展名按纯文本处理，读不出内容时由调用方收到 ParseError。"""
    suffix = path.suffix.lower()
    if suffix == ".pdf":
        return _parse_pdf(path)
    if suffix in {".docx", ".doc"}:
        if suffix == ".doc":
            raise ParseError("旧版 .doc 暂不支持，请另存为 .docx")
        return _parse_docx(path)
    if suffix in {".md", ".markdown"}:
        text = _read_text(path)
        if not text.strip():
            raise ParseError("Markdown 文件为空")
        return ParsedDoc(text=text, kind="markdown")
    if suffix in LANGUAGE_BY_EXT:
        text = _read_text(path)
        if not text.strip():
            raise ParseError("代码文件为空")
        return ParsedDoc(text=text, kind="code", meta={"extension": suffix})
    if suffix in TEXT_EXTENSIONS or suffix == "":
        text = _read_text(path)
        if not text.strip():
            raise ParseError("文本文件为空")
        return ParsedDoc(text=text, kind="text")
    raise ParseError(f"暂不支持解析 {suffix or '该'} 类型（M3 只做 PDF / Word / Markdown / 文本 / 代码）")
