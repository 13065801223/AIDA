"""代码切片：优先 tree-sitter 按符号切，缺语法包时退回行级启发式。

为什么要按符号切：把 `class OrderService {` 和一个方法体分到两个切片里，
检索"下单怎么校验库存"时两个切片都不够像。按函数/类切，再在切片头写上
`OrderService#checkStock`，召回率和可读性都会好一截。

tree-sitter 是可选依赖：语法包体积大（语言包解压后几十 MB），
桌面版允许不装——没有语法包时行为退化为"按声明行切分"，不会报错。
"""

from __future__ import annotations

import logging
import re
from pathlib import Path

from ..config import settings
from .chunking import Chunk, chunk_text, count_tokens

logger = logging.getLogger(__name__)

# 扩展名 -> tree-sitter 语言名
LANGUAGE_BY_EXT = {
    ".py": "python",
    ".js": "javascript",
    ".jsx": "javascript",
    ".ts": "typescript",
    ".tsx": "tsx",
    ".java": "java",
    ".go": "go",
    ".rs": "rust",
    ".c": "c",
    ".h": "c",
    ".cpp": "cpp",
    ".hpp": "cpp",
    ".cs": "csharp",
    ".kt": "kotlin",
    ".php": "php",
    ".rb": "ruby",
    ".swift": "swift",
    ".scala": "scala",
    ".sql": "sql",
}

# 这些节点类型代表"一个可独立引用的代码单元"
_SYMBOL_NODES = {
    "function_definition", "class_definition", "function_declaration",
    "method_definition", "method_declaration", "class_declaration",
    "interface_declaration", "struct_item", "impl_item", "enum_declaration",
    "module", "lexical_declaration", "export_statement", "decorated_definition",
}

_DECLARATION = re.compile(
    r"^\s*(?:export\s+)?(?:public|private|protected|static|final|abstract|async|def|class|"
    r"function|func|fn|struct|interface|impl|module)\b")


_CONFIGURED = False


def _configure_pack() -> None:
    """把语法缓存指到 data_dir。

    语言包默认往 `%LOCALAPPDATA%` 写缓存，在受限环境里会被拒绝；
    指到数据目录既避免权限问题，也让卸载/清缓存只动一个目录。
    """
    global _CONFIGURED
    if _CONFIGURED:
        return
    _CONFIGURED = True
    try:
        from tree_sitter_language_pack import PackConfig, configure

        cache = (settings.tree_sitter_cache_dir or "").strip()
        if not cache:
            cache = str(Path(settings.data_dir or ".aida-agent") / "tree-sitter")
        Path(cache).mkdir(parents=True, exist_ok=True)
        configure(PackConfig(cache_dir=cache))
        logger.debug("tree-sitter 语法缓存：%s", cache)
    except Exception as exc:  # noqa: BLE001 - 配不上就走启发式
        logger.info("tree-sitter 缓存目录配置失败（改用行级切分）：%s", exc)


def _parser_for(extension: str):
    language = LANGUAGE_BY_EXT.get(extension)
    if not language:
        return None
    try:
        from tree_sitter_language_pack import get_parser  # type: ignore
    except Exception:  # noqa: BLE001 - 可选依赖，缺了就走启发式
        return None
    _configure_pack()
    try:
        return get_parser(language)
    except Exception as exc:  # noqa: BLE001
        logger.info("加载 tree-sitter 语法失败（%s），改用行级切分：%s", language, exc)
        return None


def _node_name(node, source: bytes) -> str:
    """取符号名：优先 field 'name'，其次第一个 identifier 子节点。"""
    name_node = node.child_by_field_name("name")
    if name_node is None:
        for child in node.children:
            if "identifier" in child.type or child.type in {"type_identifier", "property_identifier"}:
                name_node = child
                break
    if name_node is None:
        return ""
    try:
        return source[name_node.start_byte:name_node.end_byte].decode("utf-8", "replace").strip()
    except Exception:  # noqa: BLE001
        return ""


def _split_by_ast(text: str, extension: str) -> list[tuple[str, str]] | None:
    parser = _parser_for(extension)
    if parser is None:
        return None
    source = text.encode("utf-8")
    try:
        tree = parser.parse(source)
    except Exception as exc:  # noqa: BLE001
        logger.warning("tree-sitter 解析失败，退回行级切分：%s", exc)
        return None

    blocks: list[tuple[str, str]] = []
    pending_start = 0
    for node in tree.root_node.children:
        if node.type not in _SYMBOL_NODES:
            continue
        # 符号前的内容（import/注释/常量）跟着下一个符号走，不单独成片
        start = min(pending_start, node.start_byte)
        code = source[start:node.end_byte].decode("utf-8", "replace")
        name = _node_name(node, source)
        blocks.append((name or node.type, code))
        pending_start = node.end_byte
    if pending_start < len(source):
        tail = source[pending_start:].decode("utf-8", "replace")
        if tail.strip():
            blocks.append(("", tail))
    return blocks or None


def _split_by_lines(text: str) -> list[tuple[str, str]]:
    """没有语法包时的兜底：按顶层声明行切块。"""
    lines = text.splitlines(keepends=True)
    blocks: list[tuple[str, str]] = []
    current: list[str] = []
    heading = ""
    for line in lines:
        if _DECLARATION.match(line) and current:
            blocks.append((heading, "".join(current)))
            current = []
            heading = _guess_name(line)
        elif _DECLARATION.match(line) and not current:
            heading = _guess_name(line)
        current.append(line)
    if current:
        blocks.append((heading, "".join(current)))
    return blocks


def _guess_name(line: str) -> str:
    match = re.search(r"(?:def|class|function|func|fn|struct|interface|impl|module)\s+([A-Za-z_][\w]*)",
                      line)
    if match:
        return match.group(1)
    match = re.search(r"([A-Za-z_][\w]*)\s*\(", line)
    return match.group(1) if match else ""


def chunk_code(text: str, extension: str, max_tokens: int = 800,
               overlap: int = 100) -> list[Chunk]:
    if not text.strip():
        return []
    blocks = _split_by_ast(text, extension) or _split_by_lines(text)
    if not blocks:
        return chunk_text(text, max_tokens, overlap)

    chunks: list[Chunk] = []
    buffer: list[tuple[str, str]] = []
    buffer_tokens = 0

    def flush() -> None:
        nonlocal buffer, buffer_tokens
        if not buffer:
            return
        body = "\n\n".join(part.strip("\n") for _, part in buffer if part.strip())
        heading = next((name for name, _ in buffer if name), None)
        if body.strip():
            chunks.append(Chunk(index=len(chunks), text=body,
                                tokens=count_tokens(body), heading=heading))
        buffer = []
        buffer_tokens = 0

    for name, code in blocks:
        tokens = count_tokens(code)
        if tokens > max_tokens:
            # 单个符号过长（几百行的 main）：先落掉之前的，再按 token 切
            flush()
            for index, piece in enumerate(chunk_text(code, max_tokens, overlap, heading=name or None,
                                                     start_index=len(chunks))):
                chunks.append(piece)
            continue
        if buffer and buffer_tokens + tokens > max_tokens:
            flush()
        buffer.append((name, code))
        buffer_tokens += tokens
    flush()
    return chunks
