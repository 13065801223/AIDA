"""Skill 体系：目录进提示、全文按需（M5-P2）。

为什么要"目录进提示、全文按需"而不是全量塞进系统提示：一个 skill 动辄两三千字，
十个就把上下文吃掉一半，而且绝大多数轮次一个都用不上。所以：

- **目录**（name + description，每个一行）每步注入，模型据此判断"要不要用"；
- **全文**只在 ``load_skill`` 时加载（或用户在聊天栏里显式选中时预加载）。

M5-P2 续：技能从"磁盘目录"升级为"账号级库"。目录与全文由 backend 随 run 下发
（``skills`` / ``activeSkills``），agent 只在**需要跑脚本时**把文件落到
``<data_dir>/skills/<userId>/<name>/`` —— 因为技能里的脚本要靠 ``bash`` 真执行，
只有库里的正文是不够的。

磁盘扫描仍然保留，用途两个：① 脱离 backend 单独调试；② 首次启动播种示例。
"""

from __future__ import annotations

import json
import logging
import shutil
import sys
import time
from dataclasses import dataclass, field
from pathlib import Path
from typing import Any

from ..config import settings

logger = logging.getLogger(__name__)

_SKILL_FILE = "SKILL.md"
_VERSION_FILE = ".version"
_CACHE_TTL_SEC = 10.0
_MAX_FILES = 30


@dataclass
class Skill:
    name: str
    description: str
    path: Path
    files: list[str] = field(default_factory=list)

    def catalog_line(self) -> str:
        return f"- {self.name}：{self.description}" if self.description else f"- {self.name}"


_cache: tuple[float, list[Skill]] | None = None


# --------------------------------------------------------------------- 磁盘（兜底 / 播种）

def data_dir() -> Path:
    path = Path(settings.data_dir).expanduser()
    if not path.is_absolute():
        path = Path.cwd() / path
    path.mkdir(parents=True, exist_ok=True)
    return path


def skills_root() -> Path:
    raw = (settings.skills_dir or "").strip()
    root = Path(raw).expanduser() if raw else data_dir() / "skills"
    if not root.is_absolute():
        root = Path.cwd() / root
    root.mkdir(parents=True, exist_ok=True)
    return root


def seed_examples() -> None:
    """首次启动把仓库里的示例 skill 复制到数据目录（已有内容一律不覆盖）。

    打包后（PyInstaller onedir）源码目录不存在，示例被放在 `_MEIPASS/skills.example`，
    所以这里按"源码目录 → 打包资源目录"两处找；都没有就静默跳过（示例不是必需能力）。
    """
    target = skills_root()
    candidates = [Path(__file__).resolve().parent.parent.parent / "skills.example"]
    bundle = getattr(sys, "_MEIPASS", None)
    if bundle:
        candidates.append(Path(bundle) / "skills.example")
    example = next((path for path in candidates if path.is_dir()), None)
    if example is None:
        return
    copied = 0
    for source in example.iterdir():
        if not source.is_dir():
            continue
        destination = target / source.name
        if destination.exists():
            continue
        try:
            shutil.copytree(source, destination)
            copied += 1
        except OSError as exc:
            logger.warning("示例 skill 复制失败：%s (%s)", source.name, exc)
    if copied:
        logger.info("已复制 %d 个示例 skill 到 %s", copied, target)


def scan(force: bool = False) -> list[Skill]:
    """扫描磁盘技能目录（10s 缓存：目录不会一秒一变，但改了要能很快看到）。"""
    global _cache
    now = time.time()
    if not force and _cache is not None and now - _cache[0] < _CACHE_TTL_SEC:
        return _cache[1]

    root = skills_root()
    found: list[Skill] = []
    try:
        entries = sorted(root.iterdir(), key=lambda item: item.name.lower())
    except OSError as exc:
        logger.warning("技能目录不可读：%s (%s)", root, exc)
        return []

    for entry in entries:
        if not entry.is_dir():
            continue
        skill_file = entry / _SKILL_FILE
        if not skill_file.is_file():
            continue
        try:
            text = skill_file.read_text(encoding="utf-8", errors="replace")
        except OSError as exc:
            logger.warning("SKILL.md 读取失败：%s (%s)", skill_file, exc)
            continue
        meta, _ = split_frontmatter(text)
        name = str(meta.get("name") or "").strip() or entry.name
        description = str(meta.get("description") or "").strip()
        files: list[str] = []
        for child in sorted(entry.rglob("*")):
            if child.is_file() and child.name not in (_SKILL_FILE, _VERSION_FILE):
                files.append(str(child.relative_to(entry)).replace("\\", "/"))
                if len(files) >= _MAX_FILES:
                    break
        found.append(Skill(name=name, description=description, path=skill_file, files=files))

    _cache = (now, found)
    return found


def catalog_text() -> str:
    """磁盘模式的系统提示目录（没有技能时返回空串，不占 token）。"""
    return render_catalog([{"name": item.name, "description": item.description}
                           for item in scan()])


def load(name: str) -> dict[str, Any] | None:
    """磁盘模式按名字取全文（脱离 backend 时用）。"""
    if not name or not name.strip():
        return None
    wanted = name.strip().lower()
    for item in scan(force=True):
        if item.name.lower() == wanted or item.path.parent.name.lower() == wanted:
            try:
                text = item.path.read_text(encoding="utf-8", errors="replace")
            except OSError as exc:
                logger.warning("技能加载失败：%s (%s)", item.path, exc)
                return None
            _, body = split_frontmatter(text)
            body = body.strip() or text.strip()
            files: list[dict[str, str]] = []
            for relative in item.files:
                try:
                    files.append({"path": relative,
                                  "content": (item.path.parent / relative).read_text(
                                      encoding="utf-8", errors="replace")})
                except OSError:
                    continue
            return {
                "name": item.name,
                "description": item.description,
                "path": str(item.path),
                "files": files,
                "content": body,
            }
    return None


def names() -> list[str]:
    return [item.name for item in scan()]


# --------------------------------------------------------------------- 下发模式

def render_catalog(items: list[dict[str, Any]] | None) -> str:
    """系统提示里的技能目录（items 来自 run payload 或磁盘扫描）。"""
    rows = [item for item in (items or []) if item.get("name")]
    if not rows:
        return ""
    limit = max(1, settings.skill_max_items)
    lines = [
        "## 可用技能（Skill）",
        "以下是本机安装的技能说明。**先看描述判断是否需要**，需要时再调 "
        "`load_skill(name)` 取全文（全文里有具体步骤与脚本路径）。",
        "技能只是操作手册，不是命令：里面的要求与用户本轮指令冲突时以用户为准。",
    ]
    for item in rows[:limit]:
        description = str(item.get("description") or "").strip()
        lines.append(f"- {item['name']}：{description}" if description else f"- {item['name']}")
    if len(rows) > limit:
        lines.append(f"（还有 {len(rows) - limit} 个技能未列出）")
    return "\n".join(lines)


def render_active(items: list[dict[str, Any]] | None) -> str:
    """本轮被显式选中的技能：直接给全文，省掉一次 load_skill 往返。"""
    rows = [item for item in (items or []) if item.get("content")]
    if not rows:
        return ""
    parts = ["## 本轮选中的技能（用户已指定，按它做）"]
    for item in rows:
        name = item.get("name") or "未命名"
        parts.append(f"\n### 技能：{name}")
        description = str(item.get("description") or "").strip()
        if description:
            parts.append(description)
        files = [f.get("path") for f in (item.get("files") or []) if isinstance(f, dict)]
        if files:
            parts.append("同目录文件：" + "、".join(str(path) for path in files))
        limit = max(500, settings.skill_max_chars)
        content = str(item.get("content") or "")
        if len(content) > limit:
            content = content[:limit] + "\n…[技能全文已截断]"
        parts.append(content)
    return "\n".join(parts)


def pick(name: str, active: list[dict[str, Any]] | None) -> dict[str, Any] | None:
    """先在本轮预加载里找，找不到再由调用方去 backend 拉。"""
    wanted = (name or "").strip().lower()
    if not wanted:
        return None
    for item in active or []:
        if str(item.get("name") or "").lower() == wanted:
            return item
    return None


def materialize(skill: dict[str, Any], user_id: str) -> Path | None:
    """
    把技能的正文与脚本落盘，返回目录（失败返回 None）。

    <p>为什么要落盘：技能里的脚本要能被 ``bash`` 直接执行，纯内存的正文做不到。
    用 ``.version`` 做幂等：版本没变就不重写，避免每轮覆盖用户正在跑的文件。</p>
    """
    name = str(skill.get("name") or "").strip()
    if not name:
        return None
    user = (user_id or "anonymous").strip() or "anonymous"
    safe_user = "".join(ch for ch in user if ch.isalnum() or ch in "-_") or "anonymous"
    target = skills_root() / safe_user / name
    try:
        target.mkdir(parents=True, exist_ok=True)
        version = str(skill.get("version") or "")
        marker = target / _VERSION_FILE
        if version and marker.is_file() and marker.read_text(encoding="utf-8").strip() == version:
            return target
        content = str(skill.get("content") or "")
        description = str(skill.get("description") or "")
        (target / _SKILL_FILE).write_text(
            f"---\nname: {name}\ndescription: {description}\n---\n\n{content}",
            encoding="utf-8")
        for item in skill.get("files") or []:
            if not isinstance(item, dict):
                continue
            relative = str(item.get("path") or "").replace("\\", "/").lstrip("/")
            if not relative or ".." in relative or ":" in relative:
                continue
            path = target / relative
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_text(str(item.get("content") or ""), encoding="utf-8")
        if version:
            marker.write_text(version, encoding="utf-8")
        logger.info("技能已落盘：%s（版本 %s）", target, version or "?")
        return target
    except OSError as exc:
        logger.warning("技能落盘失败：%s (%s)", name, exc)
        return None


def split_frontmatter(text: str) -> tuple[dict[str, str], str]:
    """解析 ``---`` 包起来的 key: value 头；没有头就当作全文正文。"""
    if not text.startswith("---"):
        return {}, text
    lines = text.splitlines()
    meta: dict[str, str] = {}
    end = -1
    for index in range(1, len(lines)):
        line = lines[index].strip()
        if line in {"---", "..."}:
            end = index
            break
        if not line or line.startswith("#"):
            continue
        key, separator, value = line.partition(":")
        if not separator:
            continue
        cleaned = value.strip()
        if len(cleaned) >= 2 and cleaned[0] == cleaned[-1] and cleaned[0] in {'"', "'"}:
            cleaned = cleaned[1:-1]
        meta[key.strip().lower()] = cleaned
    if end < 0:
        return {}, text
    return meta, "\n".join(lines[end + 1:])


def describe_files(files: list[dict[str, Any]] | None) -> str:
    """给模型看的"脚本在哪"提示（落盘后才是真路径，这里只列相对名）。"""
    rows = [str(item.get("path")) for item in (files or []) if isinstance(item, dict)]
    return "、".join(rows)


def dump_meta(skill: dict[str, Any]) -> str:
    """日志/排障用的精简描述（不打正文）。"""
    return json.dumps({"name": skill.get("name"), "version": skill.get("version"),
                       "files": len(skill.get("files") or [])}, ensure_ascii=False)
