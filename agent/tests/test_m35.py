"""M3.5 聊天附件单测：图片降级、文档定位、截断、失败隔离。

覆盖的重点不是"能解析"，而是**出错时的行为**：
- 模型不支持图片时不能抛异常，只能降级成文本说明；
- 一个附件坏了，其它附件与文字消息必须照常；
- 图片不能按 base64 长度算 token（否则每轮都触发全量压缩）。
"""

from __future__ import annotations

import zipfile
from pathlib import Path

import pytest
from langchain_core.messages import HumanMessage

from aida_agent import attachments, compaction
from aida_agent.attachment_text import AttachmentError, guard_zip, parse_document
from aida_agent.attachments import Attachment, AttachmentFetcher, build_user_content
from aida_agent.config import settings
from aida_agent.llm.history import build_messages

PNG = (b"\x89PNG\r\n\x1a\n" + b"\x00" * 64)


# --------------------------------------------------------------------- 工具

def make_pdf(pages: int, path: Path, line: str = "redis host 10.20.30.41 port 6379") -> Path:
    """手写最小合法 PDF：不引 reportlab，也不往仓库塞二进制。"""
    objects: list[bytes] = []
    kids = " ".join(f"{3 + index * 2} 0 R" for index in range(pages))
    objects.append(b"<< /Type /Catalog /Pages 2 0 R >>")
    objects.append(f"<< /Type /Pages /Kids [{kids}] /Count {pages} >>".encode())
    font_obj = 3 + pages * 2
    for index in range(pages):
        content = (f"BT /F1 11 Tf 40 760 Td ({line} - page {index + 1}) Tj ET").encode()
        objects.append(
            f"<< /Type /Page /Parent 2 0 R /MediaBox [0 0 595 842] "
            f"/Resources << /Font << /F1 {font_obj} 0 R >> >> /Contents {4 + index * 2} 0 R >>".encode())
        objects.append(b"<< /Length " + str(len(content)).encode() + b" >>\nstream\n"
                       + content + b"\nendstream")
    objects.append(b"<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica >>")

    out = bytearray(b"%PDF-1.4\n")
    offsets: list[int] = []
    for number, body in enumerate(objects, start=1):
        offsets.append(len(out))
        out += f"{number} 0 obj\n".encode() + body + b"\nendobj\n"
    xref = len(out)
    out += f"xref\n0 {len(objects) + 1}\n".encode() + b"0000000000 65535 f \n"
    for offset in offsets:
        out += f"{offset:010d} 00000 n \n".encode()
    out += (f"trailer\n<< /Size {len(objects) + 1} /Root 1 0 R >>\nstartxref\n{xref}\n%%EOF\n").encode()
    path.write_bytes(bytes(out))
    return path


class FakeFetcher(AttachmentFetcher):
    """不发 HTTP：把 fileId 映射到固定字节，缺失的 fileId 模拟读取失败。"""

    def __init__(self, files: dict[str, tuple[str, bytes]]):
        super().__init__("http://127.0.0.1:8080", "t" * 32, "u1")
        self._files = files

    async def download(self, attachment: Attachment, dest_dir: Path) -> Path:
        entry = self._files.get(attachment.file_id)
        if entry is None:
            raise AttachmentError("模拟读取失败 HTTP 404")
        name, payload = entry
        dest = dest_dir / f"{attachment.file_id}{Path(name).suffix}"
        dest.write_bytes(payload)
        return dest


def meta(file_id: str, kind: str, name: str, size: int = 0, caption: str = "") -> Attachment:
    return Attachment(file_id=file_id, kind=kind, name=name, mime="", size_bytes=size, caption=caption)


# --------------------------------------------------------------------- 图片

@pytest.mark.asyncio
async def test_image_inlined_when_model_supports_vision(workdir):
    prepared = await build_user_content(
        [meta("f1", "image", "shot.png", len(PNG))],
        fetcher=FakeFetcher({"f1": ("shot.png", PNG)}),
        text="看看这个", vision=True, temp_dir=workdir / "tmp")

    assert prepared.images_inlined == 1
    assert prepared.parts[0]["type"] == "text"
    assert "看看这个" in prepared.parts[0]["text"]
    assert "[图片 1：shot.png]" in prepared.parts[0]["text"]
    image_part = prepared.parts[1]
    assert image_part["type"] == "image_url"
    assert image_part["image_url"]["url"].startswith("data:image/png;base64,")


@pytest.mark.asyncio
async def test_image_degrades_to_text_without_vision(workdir):
    """P3 的硬要求：不支持图片时给明确文本，不抛异常、不 400。"""
    prepared = await build_user_content(
        [meta("f1", "image", "shot.png", len(PNG))],
        fetcher=FakeFetcher({"f1": ("shot.png", PNG)}),
        text="看看这个", vision=False, temp_dir=workdir / "tmp")

    assert prepared.images_inlined == 0
    assert prepared.degraded is True
    assert all(part["type"] != "image_url" for part in prepared.parts)
    text = prepared.parts[0]["text"]
    assert "当前模型不支持图片" in text
    # 用户原话必须还在：降级的是附件，不是整条消息
    assert "看看这个" in text


# --------------------------------------------------------------------- 文档

def test_pdf_keeps_page_markers_and_page_limit(workdir):
    path = make_pdf(25, workdir / "long.pdf")
    parsed = parse_document(path, "pdf", "long.pdf")

    assert "[第1页]" in parsed.text
    assert "[第20页]" in parsed.text
    assert "[第21页]" not in parsed.text
    assert "只读了前 20 页" in parsed.text
    assert parsed.truncated is True
    assert parsed.pages == 25


def test_pdf_truncates_by_chars(workdir, monkeypatch):
    monkeypatch.setattr(settings, "attachment_max_chars", 120)
    path = make_pdf(5, workdir / "chatty.pdf")
    parsed = parse_document(path, "pdf", "chatty.pdf")

    assert "已截断" in parsed.text
    assert len(parsed.text) < 600
    assert parsed.truncated is True


def make_blank_pdf(path: Path) -> Path:
    """一页、内容流为空：模拟"只有图、没有文字层"的扫描件。"""
    objects = [
        b"<< /Type /Catalog /Pages 2 0 R >>",
        b"<< /Type /Pages /Kids [3 0 R] /Count 1 >>",
        b"<< /Type /Page /Parent 2 0 R /MediaBox [0 0 595 842] /Contents 4 0 R >>",
        b"<< /Length 0 >>\nstream\n\nendstream",
    ]
    out = bytearray(b"%PDF-1.4\n")
    offsets: list[int] = []
    for number, body in enumerate(objects, start=1):
        offsets.append(len(out))
        out += f"{number} 0 obj\n".encode() + body + b"\nendobj\n"
    xref = len(out)
    out += f"xref\n0 {len(objects) + 1}\n".encode() + b"0000000000 65535 f \n"
    for offset in offsets:
        out += f"{offset:010d} 00000 n \n".encode()
    out += (f"trailer\n<< /Size {len(objects) + 1} /Root 1 0 R >>\nstartxref\n{xref}\n%%EOF\n").encode()
    path.write_bytes(bytes(out))
    return path


def test_pdf_without_text_reports_scan(workdir):
    """扫描件读不出字：必须给出明确原因，而不是返回空字符串。"""
    path = make_blank_pdf(workdir / "scan.pdf")
    with pytest.raises(AttachmentError) as info:
        parse_document(path, "pdf", "scan.pdf")
    assert "扫描件" in str(info.value) or "OCR" in str(info.value)


def test_xlsx_keeps_sheet_and_row_numbers(workdir):
    from openpyxl import Workbook

    book = Workbook()
    sheet = book.active
    sheet.title = "销售"
    sheet.append(["城市", "金额"])
    for index in range(250):
        sheet.append([f"城市{index}", index + 1])
    extra = book.create_sheet("汇总")
    extra.append(["合计", 31375])
    path = workdir / "sales.xlsx"
    book.save(path)

    parsed = parse_document(path, "xlsx", "sales.xlsx")

    assert "[Sheet: 销售]" in parsed.text
    assert "[Sheet: 汇总]" in parsed.text
    # 表头必须保留，且行号可定位
    assert "1: 城市 | 金额" in parsed.text
    assert "2: 城市0 | 1" in parsed.text
    assert "只读前 200 行" in parsed.text
    assert parsed.truncated is True


def test_xlsx_column_limit(workdir, monkeypatch):
    from openpyxl import Workbook

    monkeypatch.setattr(settings, "attachment_xlsx_max_cols", 3)
    book = Workbook()
    sheet = book.active
    sheet.append(["a", "b", "c", "d", "e"])
    path = workdir / "wide.xlsx"
    book.save(path)

    parsed = parse_document(path, "xlsx", "wide.xlsx")
    assert "1: a | b | c" in parsed.text
    assert "| d" not in parsed.text


def test_zip_bomb_is_rejected(workdir):
    bomb = workdir / "bomb.docx"
    with zipfile.ZipFile(bomb, "w", zipfile.ZIP_DEFLATED) as archive:
        archive.writestr("word/document.xml", b"\x00" * (5 * 1024 * 1024))
    with pytest.raises(AttachmentError):
        guard_zip(bomb)


def test_fake_docx_reports_clear_failure(workdir):
    """改后缀的假文档：报"不是合法的 Office 文档"，不是抛栈。"""
    fake = workdir / "fake.docx"
    fake.write_bytes(b"not a zip at all")
    with pytest.raises(AttachmentError):
        parse_document(fake, "docx", "fake.docx")


# --------------------------------------------------------------------- 失败隔离

@pytest.mark.asyncio
async def test_one_bad_attachment_does_not_break_others(workdir):
    pdf = make_pdf(1, workdir / "ok.pdf")
    prepared = await build_user_content(
        [meta("f1", "pdf", "ok.pdf"), meta("missing", "pdf", "gone.pdf"),
         meta("bad", "docx", "fake.docx")],
        fetcher=FakeFetcher({"f1": ("ok.pdf", pdf.read_bytes()),
                             "bad": ("fake.docx", b"not a zip")}),
        text="帮我看看这几份", vision=True, temp_dir=workdir / "tmp")

    text = prepared.parts[0]["text"]
    assert "[第1页]" in text                     # 好的那份照常解析
    assert "gone.pdf 读取失败" in text            # 缺的给出原因
    assert "fake.docx 解析失败" in text           # 坏的给出原因
    assert prepared.documents_parsed == 1
    assert len(prepared.failures) == 2


# --------------------------------------------------------------------- token 估算

def test_image_token_cost_is_fixed_not_base64_length():
    huge = "data:image/png;base64," + "A" * 2_000_000
    message = HumanMessage(content=[
        {"type": "text", "text": "这张图写了什么"},
        {"type": "image_url", "image_url": {"url": huge}},
    ])

    tokens = compaction.estimate_tokens([message])

    # 文本 ~8 + 图片固定 1200；如果按 base64 长度算会是 57 万
    assert 1000 < tokens < 1500
    assert "base64" not in compaction._text_of(message)
    assert "[图片]" in compaction._text_of(message)


def test_build_messages_uses_attachment_parts():
    parts = [{"type": "text", "text": "带附件的一句话"}]
    messages = build_messages([], "原始文本", parts)
    assert isinstance(messages[-1].content, list)
    assert messages[-1].content[0]["text"] == "带附件的一句话"


def test_model_spec_vision_three_states():
    """未确认 ≠ 不支持：换模型后没探测过时，图片要照常发（由厂商端点裁决）。"""
    from aida_agent.llm.client import ModelSpec

    base = {"baseUrl": "http://127.0.0.1:9999/v1", "model": "m"}

    assert ModelSpec.from_payload({**base, "vision": True, "visionState": "SUPPORTED"}).supports_images
    # 未确认：放行
    assert ModelSpec.from_payload({**base, "vision": False,
                                   "visionState": ""}).supports_images
    # 明确不支持：降级
    assert not ModelSpec.from_payload({**base, "vision": False,
                                       "visionState": "UNSUPPORTED"}).supports_images


def test_parse_meta_ignores_invalid_entries():
    rows = attachments.parse_meta([
        {"fileId": "f1", "kind": "image", "name": "a.png"},
        {"kind": "pdf"},          # 缺 fileId
        "junk",
        None,
    ])
    assert len(rows) == 1
    assert rows[0].file_id == "f1"
