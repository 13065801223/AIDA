"""聊天附件 → 文本（M3.5 P2）。

只做一件事：把 PDF / DOCX / XLSX 变成"带定位信息的纯文本"。

为什么定位信息必须保留：
- 用户问"第 3 页讲什么"，模型得先知道哪一段属于第 3 页；
- 用户问"某列合计"，模型得知道哪一行是表头、来自哪个 sheet。
丢掉页码与 sheet 名，附件就退化成"一大坨文字"，问题也就答不准。

为什么不直接复用 ``kb.parsers.parse()`` 的结果：
- 知识库切片要的是连续文本（页码对检索没有意义）；
- 对话要的是"可指认的位置"。所以这里用同一批解析库（pypdf / python-docx），
  但按页/按 sheet 组织，并在这里做截断。
"""

from __future__ import annotations

import logging
import zipfile
from dataclasses import dataclass
from pathlib import Path

from .config import settings

logger = logging.getLogger(__name__)

# 截断标记：必须显式出现在文本里，模型才会照实说"只读了前 N 页"
TRUNCATED = "（已截断）"


class AttachmentError(Exception):
    """附件读不出来（内容层面）。调用方把原因拼进消息，不影响其它附件。"""


@dataclass(slots=True)
class ParsedAttachment:
    name: str
    text: str
    kind: str
    pages: int = 0
    truncated: bool = False


# --------------------------------------------------------------------- 安全

def guard_zip(path: Path) -> None:
    """docx/xlsx 是 zip：解压前先看条目数与解压后大小（zip bomb）。

    ``openpyxl`` / ``python-docx`` 都会自己解压，限制只能加在它们之前；
    不检查的后果不是"慢"，而是把磁盘写满。
    """
    try:
        with zipfile.ZipFile(path) as archive:
            infos = archive.infolist()
            if len(infos) > settings.attachment_zip_max_entries:
                raise AttachmentError(
                    f"压缩包条目过多（{len(infos)} > {settings.attachment_zip_max_entries}），已拒绝解析")
            total = sum(info.file_size for info in infos)
            if total > settings.attachment_zip_max_bytes:
                raise AttachmentError(
                    f"解压后体积过大（{total // (1024 * 1024)}MB），已拒绝解析")
            for info in infos:
                # 单条目压缩比异常（>200 倍且解压后 >1MB）视为可疑
                if info.compress_size > 0 and info.file_size > 1024 * 1024:
                    if info.file_size / info.compress_size > 200:
                        raise AttachmentError(f"压缩比异常（{info.filename}），已拒绝解析")
    except zipfile.BadZipFile as exc:
        raise AttachmentError(f"不是合法的 Office 文档（zip 头损坏）：{exc}") from exc


# --------------------------------------------------------------------- PDF

def _pdf_text(path: Path) -> tuple[str, int, bool, bool]:
    """返回 (带页码的文本, 总页数, 是否因页数截断, 是否因字数截断)。"""
    try:
        from pypdf import PdfReader
    except ImportError as exc:  # pragma: no cover
        raise AttachmentError("服务端缺少 pypdf，无法解析 PDF") from exc

    reader = PdfReader(str(path))
    total = len(reader.pages)
    limit_pages = max(1, settings.attachment_pdf_max_pages)
    limit_chars = max(200, settings.attachment_max_chars)

    blocks: list[str] = []
    used = 0
    chars_cut = False
    read_pages = 0
    any_text = False
    for index in range(min(total, limit_pages)):
        try:
            page_text = (reader.pages[index].extract_text() or "").strip()
        except Exception as exc:  # noqa: BLE001 - 单页失败不该毁掉整份文档
            logger.warning("PDF 第 %s 页解析失败：%s", index + 1, exc)
            page_text = ""
        read_pages += 1
        header = f"[第{index + 1}页]"
        if not page_text:
            # 扫描件读不出字：明说，而不是留空让模型以为这页本来就没内容
            block = f"{header}\n（本页没有可提取的文本，可能是图片或扫描页）"
        else:
            any_text = True
            block = f"{header}\n{page_text}"
        if used + len(block) > limit_chars:
            remaining = max(0, limit_chars - used)
            if remaining > 80:
                blocks.append(block[:remaining] + "\n" + TRUNCATED)
            chars_cut = True
            break
        blocks.append(block)
        used += len(block)

    text = "\n\n".join(blocks)
    if not any_text:
        # 一页正文都没读到：与其返回一堆"这页是图片"，不如给出明确失败原因
        raise AttachmentError("PDF 中没有可提取的文本（可能是扫描件或纯图片，M3.5 不做 OCR）")
    return text, total, read_pages < total, chars_cut


# --------------------------------------------------------------------- DOCX

def _docx_text(path: Path) -> str:
    """复用知识库的 docx 解析（段落 + 表格），只做字数截断。"""
    from .kb import parsers

    parsed = parsers.parse(path)
    text = parsed.text
    limit = max(200, settings.attachment_max_chars)
    if len(text) > limit:
        return text[:limit] + "\n" + TRUNCATED
    return text


# --------------------------------------------------------------------- XLSX

def _cell(value: object) -> str:
    if value is None:
        return ""
    if isinstance(value, float) and value.is_integer():
        # 1.0 和 1 在表格里是同一个数；原样输出会让模型把"合计 3.0"当字符串
        return str(int(value))
    return str(value).replace("\n", " ").strip()


def _xlsx_text(path: Path) -> tuple[str, bool]:
    try:
        from openpyxl import load_workbook
    except ImportError as exc:  # pragma: no cover
        raise AttachmentError("服务端缺少 openpyxl，无法解析 Excel") from exc

    guard_zip(path)
    # read_only：不把 20MB 的表格全量读进内存；
    # data_only：读缓存值而不是公式文本——用户的"合计"往往就是公式算出来的缓存值
    workbook = load_workbook(filename=str(path), read_only=True, data_only=True)
    limit_rows = max(1, settings.attachment_xlsx_max_rows)
    limit_cols = max(1, settings.attachment_xlsx_max_cols)
    limit_chars = max(200, settings.attachment_max_chars)
    blocks: list[str] = []
    used = 0
    truncated = False
    try:
        for sheet in workbook.worksheets:
            lines: list[str] = [f"[Sheet: {sheet.title}]"]
            row_count = 0
            last_row = 0
            for row_number, row in enumerate(
                    sheet.iter_rows(min_row=1, max_row=limit_rows, max_col=limit_cols,
                                    values_only=True), start=1):
                last_row = row_number
                cells = [_cell(value) for value in row]
                # 去掉行尾的空列：读取范围固定到 30 列，但不该把 28 个空单元格
                # 也塞给模型——既浪费上下文，也让"第 1 行是表头"变得难认
                while cells and not cells[-1]:
                    cells.pop()
                if not any(cells):
                    continue
                # 行号很重要："某行的值"要靠它定位
                lines.append(f"{row_number}: " + " | ".join(cells))
                row_count += 1
            try:
                total_rows = sheet.max_row or last_row
            except Exception:  # noqa: BLE001 - read_only 模式下 max_row 可能不可靠
                total_rows = last_row
            if total_rows and total_rows > limit_rows:
                lines.append(f"{TRUNCATED}本 sheet 只读前 {limit_rows} 行（共约 {total_rows} 行）")
                truncated = True
            block = "\n".join(lines)
            if used + len(block) > limit_chars:
                remaining = max(0, limit_chars - used)
                blocks.append(block[:remaining] + "\n" + TRUNCATED)
                truncated = True
                break
            blocks.append(block)
            used += len(block)
        if not blocks:
            raise AttachmentError("Excel 里没有可读的内容（所有 sheet 都是空表）")
    finally:
        workbook.close()
    return "\n\n".join(blocks), truncated


# --------------------------------------------------------------------- 入口

def parse_document(path: Path, kind: str, name: str) -> ParsedAttachment:
    """按类型解析；失败抛 {@link AttachmentError}（由调用方隔离）。"""
    kind = (kind or "").lower()
    if kind == "pdf":
        text, pages, page_cut, char_cut = _pdf_text(path)
        notes = []
        if page_cut:
            notes.append(f"只读了前 {settings.attachment_pdf_max_pages} 页（共 {pages} 页）")
        if char_cut:
            notes.append(f"正文超过 {settings.attachment_max_chars} 字，后面已省略")
        if notes:
            text = text + "\n\n" + TRUNCATED + "；".join(notes)
        return ParsedAttachment(name=name, text=text, kind=kind, pages=pages,
                                truncated=page_cut or char_cut)
    if kind == "docx":
        guard_zip(path)
        text = _docx_text(path)
        return ParsedAttachment(name=name, text=text, kind=kind,
                                truncated=TRUNCATED in text)
    if kind == "xlsx":
        text, truncated = _xlsx_text(path)
        return ParsedAttachment(name=name, text=text, kind=kind, truncated=truncated)
    raise AttachmentError(f"暂不支持解析的类型：{kind or '未知'}")
