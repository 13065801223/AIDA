"""工具层单测：每个工具 happy path + 典型失败路径。

约定：工具永远不抛异常，失败必须是 ``ok=False`` + ``error_code``，
否则模型读不到失败原因，图会直接崩。
"""

from __future__ import annotations

from pathlib import Path

from aida_agent.tools import files, shell
from aida_agent.tools.result import (
    ERR_BINARY,
    ERR_INVALID_ARGUMENT,
    ERR_NOT_FOUND,
)


def test_write_read_roundtrip(fake_home: Path):
    written = files.write_file("Desktop/日报.md", "# 今日\n完成 M1")
    assert written.ok, written.preview
    assert "已写入" in written.preview

    target = fake_home / "Desktop" / "日报.md"
    assert target.exists()

    read = files.read_file("Desktop/日报.md")
    assert read.ok
    assert "完成 M1" in read.preview
    assert read.data["totalLines"] == 2


def test_read_missing_file(fake_home: Path):
    result = files.read_file("nope.txt")
    assert not result.ok
    assert result.error_code == ERR_NOT_FOUND


def test_read_binary_rejected(fake_home: Path):
    (fake_home / "bin.dat").write_bytes(b"\x00\x01\x02")
    result = files.read_file("bin.dat")
    assert not result.ok
    assert result.error_code == ERR_BINARY


def test_read_offset_limit(fake_home: Path):
    files.write_file("lines.txt", "\n".join(f"L{i}" for i in range(10)))
    result = files.read_file("lines.txt", offset=5, limit=2)
    assert result.ok
    assert result.truncated
    assert "L5" in result.preview and "L6" in result.preview
    assert "L7" not in result.preview


def test_edit_file_requires_exact_match(fake_home: Path):
    files.write_file("a.txt", "hello world")
    missing = files.edit_file("a.txt", "not-there", "x")
    assert not missing.ok
    assert missing.error_code == ERR_NOT_FOUND

    ok = files.edit_file("a.txt", "world", "AIDA")
    assert ok.ok
    assert (fake_home / "a.txt").read_text(encoding="utf-8") == "hello AIDA"


def test_edit_file_replaces_only_first(fake_home: Path):
    files.write_file("b.txt", "x x x")
    result = files.edit_file("b.txt", "x", "y")
    assert result.ok
    assert (fake_home / "b.txt").read_text(encoding="utf-8") == "y x x"


def test_list_dir_marks_dirs(fake_home: Path):
    (fake_home / "sub").mkdir()
    files.write_file("sub/f.txt", "data")
    result = files.list_dir(".")
    assert result.ok
    assert "<目录> sub" in result.preview


def test_glob_finds_files(fake_home: Path):
    files.write_file("Desktop/a.txt", "1")
    files.write_file("Desktop/b.md", "2")
    result = files.glob_files("Desktop/*.txt")
    assert result.ok
    assert "a.txt" in result.preview
    assert "b.md" not in result.preview


def test_glob_no_match_is_success(fake_home: Path):
    result = files.glob_files("nothing/**/*.zzz")
    assert result.ok
    assert "无匹配" in result.preview


def test_invalid_path_does_not_raise(fake_home: Path):
    result = files.write_file("", "x")
    assert not result.ok
    assert result.error_code == ERR_INVALID_ARGUMENT


def test_bash_echo(fake_home: Path):
    result = shell.run_bash("echo aida-m1")
    assert result.ok, result.preview
    assert "aida-m1" in result.preview


def test_bash_nonzero_exit_is_failure(fake_home: Path):
    result = shell.run_bash("cmd /c exit 3")
    assert not result.ok
    assert "退出码 3" in result.preview
