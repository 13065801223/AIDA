"""AIDA 桌面发行构建（P6.4）。

一条命令产出：
  packaging/dist/AIDA-<version>/            可运行的绿色目录（AIDA.exe 双击即用）
  packaging/dist/AIDA-Setup-<version>.exe   Inno Setup 安装包（安装到 %LOCALAPPDATA%\\Programs）
  packaging/dist/AIDA-<version>.zip         自动更新用的整目录压缩包
  packaging/dist/latest.json                更新清单（version/url/sha256）
  packaging/dist/SHA256SUMS.txt             校验和

组成：
  jlink 裁剪 JRE 21（约 50MB） + Spring Boot jar（含前端静态资源）
  PyInstaller onedir 打包 agent（含 WebView2 无关的 Python 运行时）
  PyInstaller onedir 打包桌面壳（AIDA.exe）+ onefile 更新助手（aida-update.exe）

用法：
  desktop\\.venv\\Scripts\\python.exe packaging\\build.py
  ... --skip-frontend --skip-agent     # 只重打壳/安装包时用
  ... --update-base-url https://dl.example.com/aida
"""

from __future__ import annotations

import argparse
import hashlib
import json
import os
import shutil
import subprocess
import sys
import time
import zipfile
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
PACKAGING = ROOT / "packaging"
DIST = PACKAGING / "dist"
BUILD = PACKAGING / "build"
TMP = ROOT / ".tmp" / "build"
# 每次构建用独立目录：受限环境里"删目录"可能被安全策略拦下（EPERM），
# 用时间戳目录代替 rmtree，既避免失败，也保留上一版便于对比
STAMP = time.strftime("%Y%m%d-%H%M%S")

JAVA_HOME = Path(os.environ.get("JAVA_HOME", r"C:\Users\86130\.jdks\corretto-21.0.6"))
JLINK = JAVA_HOME / "bin" / "jlink.exe"
DOTNET = shutil.which("dotnet") or r"C:\Program Files\dotnet\dotnet.exe"
AGENT_PY = ROOT / "agent" / ".venv" / "Scripts" / "python.exe"
DESKTOP_PY = ROOT / "desktop" / ".venv" / "Scripts" / "python.exe"
# Windows 上 npm/mvn 是 .cmd 包装脚本：subprocess 不带 shell 时必须给完整文件名
NPM = shutil.which("npm.cmd") or shutil.which("npm") or "npm.cmd"
MVN = shutil.which("mvn.cmd") or shutil.which("mvn") or "mvn.cmd"

# Spring Boot 常用模块 + 本项目实际用到的：sql、naming(JNDI)、management(actuator)、
# xml(Jackson XML 不用但 Spring 会碰)、crypto(HTTPS/JWT)、zipfs(嵌套 jar)。
JLINK_MODULES = ",".join([
    "java.base", "java.compiler", "java.desktop", "java.instrument", "java.logging",
    "java.management", "java.naming", "java.net.http", "java.prefs", "java.rmi",
    "java.scripting", "java.security.jgss", "java.security.sasl", "java.sql",
    "java.transaction.xa", "java.xml", "java.xml.crypto",
    "jdk.charsets", "jdk.crypto.cryptoki", "jdk.crypto.ec", "jdk.httpserver",
    "jdk.localedata", "jdk.management", "jdk.naming.dns", "jdk.unsupported", "jdk.zipfs",
])


def log(message: str) -> None:
    print(f"[{time.strftime('%H:%M:%S')}] {message}", flush=True)


def run(command: list[str], cwd: Path | None = None, env: dict | None = None,
        timeout: int = 3600) -> None:
    log("$ " + " ".join(command))
    merged = dict(os.environ)
    merged.pop("SERVER__PORT", None)
    merged["TEMP"] = str(TMP)
    merged["TMP"] = str(TMP)
    if env:
        merged.update(env)
    result = subprocess.run(command, cwd=str(cwd or ROOT), env=merged, timeout=timeout)
    if result.returncode != 0:
        raise SystemExit(f"命令失败（exit={result.returncode}）：{' '.join(command)}")


def version() -> str:
    text = (ROOT / "desktop" / "aida_desktop" / "__init__.py").read_text(encoding="utf-8")
    for line in text.splitlines():
        if line.startswith("__version__"):
            return line.split("=")[1].strip().strip('"').strip("'")
    return "0.0.0"


def build_frontend() -> None:
    log("== 前端：npm run build（产物给 jar 的 static/ 用）")
    # 先自己删 dist：vite 的 emptyOutDir 走 node 的删除实现，
    # 在受限环境里会撞上 safe-delete 的锁目录（EPERM）。目录不存在时 vite 直接跳过清理。
    shutil.rmtree(ROOT / "frontend" / "dist", ignore_errors=True)
    run([NPM, "run", "build"], cwd=ROOT / "frontend")


def build_backend() -> Path:
    log("== 后端：mvn package（含前端静态资源）")
    run([MVN, "-q", "-DskipTests", "package"], cwd=ROOT / "backend")
    jar = ROOT / "backend" / "target" / "aida-backend.jar"
    if not jar.is_file():
        raise SystemExit("没有产出 backend/target/aida-backend.jar")
    return jar


def latest(prefix: str) -> Path | None:
    candidates = sorted(BUILD.glob(f"{prefix}-*"), key=lambda p: p.stat().st_mtime, reverse=True)
    return candidates[0] if candidates else None


def build_runtime(out: Path) -> None:
    log(f"== jlink：裁剪 JRE 21 → {out}")
    base = [str(JLINK), "--add-modules", JLINK_MODULES, "--strip-debug",
            "--no-header-files", "--no-man-pages", "--output", str(out)]
    try:
        run(base + ["--compress=zip-6", "--include-locales=en,zh"])
    except SystemExit:
        # JDK 21 早期版本只认 --compress=2
        log("zip-6 压缩不被支持，回退 --compress=2")
        run(base + ["--compress=2"])


def build_agent(out: Path) -> None:
    log("== agent：PyInstaller onedir")
    work = BUILD / f"agent-work-{STAMP}"
    run([
        str(AGENT_PY), "-m", "PyInstaller", "--noconfirm", "--clean", "--onedir", "--console",
        "--name", "aida-agent",
        "--distpath", str(out), "--workpath", str(work), "--specpath", str(work),
        "--collect-submodules", "aida_agent",
        "--collect-submodules", "acp",
        "--collect-submodules", "uvicorn",
        "--collect-data", "uvicorn",
        "--collect-submodules", "langgraph",
        "--collect-data", "langgraph",
        "--collect-submodules", "qdrant_client",
        "--collect-data", "tree_sitter_language_pack",
        "--collect-all", "tiktoken",
        "--collect-all", "playwright",
        "--hidden-import", "aiosqlite",
        "--hidden-import", "tiktoken_ext",
        "--hidden-import", "tiktoken_ext.openai_public",
        "--hidden-import", "langgraph.checkpoint.sqlite.aio",
        "--hidden-import", "qdrant_client.local.qdrant_local",
        "--hidden-import", "uvicorn.logging",
        "--hidden-import", "uvicorn.loops.auto",
        "--hidden-import", "uvicorn.protocols.http.auto",
        "--hidden-import", "uvicorn.protocols.websockets.auto",
        "--hidden-import", "uvicorn.lifespan.on",
        "--add-data", f"{ROOT / 'agent' / 'skills.example'};skills.example",
        str(PACKAGING / "agent_entry.py"),
    ], cwd=ROOT / "agent")


def make_icon() -> Path:
    icon = BUILD / "aida.ico"
    if icon.is_file():
        return icon
    log("== 图标：代码绘制（避免二进制资源进仓库）")
    sys.path.insert(0, str(ROOT / "desktop"))
    from aida_desktop.shell import make_icon as draw  # noqa: PLC0415

    image = draw()
    icon.parent.mkdir(parents=True, exist_ok=True)
    image.save(icon, sizes=[(16, 16), (24, 24), (32, 32), (48, 48), (64, 64), (128, 128), (256, 256)])
    return icon


def build_shell(out: Path, icon: Path) -> None:
    log("== 壳：PyInstaller onedir（windowed）")
    work = BUILD / f"shell-work-{STAMP}"
    run([
        str(DESKTOP_PY), "-m", "PyInstaller", "--noconfirm", "--clean", "--onedir", "--windowed",
        "--name", "AIDA", "--icon", str(icon),
        "--distpath", str(out), "--workpath", str(work), "--specpath", str(work),
        "--collect-all", "pystray",
        "--collect-all", "PIL",
        "--hidden-import", "tkinter",
        "--hidden-import", "tkinter.ttk",
        str(PACKAGING / "shell_entry.py"),
    ], cwd=ROOT / "desktop")


def build_native_shell(out: Path, icon: Path) -> None:
    """原生窗口壳：.NET 8 + WebView2，单文件自包含（约 64MB）。"""
    log("== 原生壳：dotnet publish（WinForms + WebView2）")
    project = ROOT / "desktop" / "shell-native" / "AidaShell.csproj"
    run([
        DOTNET, "publish", str(project),
        "-c", "Release", "-r", "win-x64", "--self-contained", "true",
        "-o", str(out),
        f"-p:ApplicationIcon={icon}",
    ], cwd=ROOT / "desktop" / "shell-native")


def build_updater(out: Path, icon: Path) -> None:
    log("== 更新助手：PyInstaller onefile")
    work = BUILD / f"update-work-{STAMP}"
    run([
        str(DESKTOP_PY), "-m", "PyInstaller", "--noconfirm", "--clean", "--onefile", "--console",
        "--name", "aida-update", "--icon", str(icon),
        "--distpath", str(out), "--workpath", str(work), "--specpath", str(work),
        "--paths", str(ROOT / "desktop"),
        str(PACKAGING / "update_entry.py"),
    ], cwd=ROOT / "desktop")


def stage(jar: Path, runtime: Path, agent_dist: Path, shell_dist: Path, updater_dist: Path,
          native_dist: Path, ver: str) -> Path:
    log("== 组装发行目录")
    target = DIST / f"AIDA-{ver}"
    if target.exists():
        # 不删除：改名保留上一版，避免受限环境里 rmtree 被拦
        target.rename(DIST / f"AIDA-{ver}.old-{STAMP}")
    target.mkdir(parents=True)
    shutil.copytree(shell_dist, target, dirs_exist_ok=True)
    shutil.copytree(runtime, target / "runtime")
    (target / "backend").mkdir()
    shutil.copy2(jar, target / "backend" / "aida-backend.jar")
    shutil.copytree(agent_dist, target / "agent")
    shutil.copy2(updater_dist / "aida-update.exe", target / "aida-update.exe")
    # 整个目录一起拷：WebView2Loader.dll 等原生库必须与 exe 同级（单文件不再释放到 %TEMP%）
    for item in native_dist.iterdir():
        if item.is_file() and item.suffix.lower() in {".exe", ".dll"}:
            shutil.copy2(item, target / item.name)
        elif item.is_dir() and item.name == "runtimes":
            shutil.copytree(item, target / item.name, dirs_exist_ok=True)
    shutil.copy2(ROOT / "desktop" / "desktop.default.json", target / "desktop.json")
    # OpenClaw 的稳定接入入口：放到安装目录根，OpenClaw 配置只引用这个路径
    (target / "aida-acp.cmd").write_text(
        '@echo off\r\n"%~dp0agent\\aida-agent.exe" --acp %*\r\n', encoding="ascii")
    (target / "VERSION").write_text(ver + "\n", encoding="utf-8")
    return target


def make_zip(target: Path, ver: str) -> Path:
    log("== 更新包：整目录 zip（供自动更新使用）")
    archive = DIST / f"AIDA-{ver}.zip"
    with zipfile.ZipFile(archive, "w", compression=zipfile.ZIP_DEFLATED, compresslevel=3) as zf:
        for path in sorted(target.rglob("*")):
            if path.is_file():
                zf.write(path, path.relative_to(target))
    return archive


def sha256(path: Path) -> str:
    digest = hashlib.sha256()
    with open(path, "rb") as handle:
        for chunk in iter(lambda: handle.read(1024 * 1024), b""):
            digest.update(chunk)
    return digest.hexdigest()


def find_iscc() -> Path | None:
    """按优先级找 ISCC：环境变量 → 本地解包目录 → 常规安装位置。"""
    candidates = [
        Path(os.environ["AIDA_ISCC"]) if os.environ.get("AIDA_ISCC") else None,
        # 本机没有管理员权限装 Inno Setup 时，用 innoextract 解出来的编译器
        ROOT / ".tmp" / "innosetup" / "is6" / "app" / "ISCC.exe",
        Path(os.environ.get("LOCALAPPDATA", "")) / "Programs" / "Inno Setup 6" / "ISCC.exe",
        Path(r"C:\Program Files (x86)\Inno Setup 6\ISCC.exe"),
        Path(r"C:\Program Files\Inno Setup 6\ISCC.exe"),
        Path(r"C:\Program Files (x86)\Inno Setup 7\ISCC.exe"),
    ]
    for candidate in candidates:
        if candidate and candidate.is_file():
            return candidate
    return None


def build_installer(target: Path, ver: str, icon: Path) -> Path | None:
    iscc = find_iscc()
    if not iscc:
        log("!! 未找到 Inno Setup（ISCC.exe），跳过安装包；仍产出绿色目录与 zip")
        log("   安装：winget install JRSoftware.InnoSetup")
        return None
    log("== 安装包：Inno Setup")
    # Inno 6.2 的脚本解析器要求 UTF-8 带 BOM，否则中文会被当 ANSI 拆坏引号
    script = PACKAGING / "aida.iss"
    raw = script.read_bytes()
    if not raw.startswith(b"\xef\xbb\xbf"):
        script.write_bytes(b"\xef\xbb\xbf" + raw)
    # 直接输出到 dist：中途再 move 一次会触发"覆盖已有文件"，在受限环境里可能被拦
    output = DIST
    output.mkdir(parents=True, exist_ok=True)
    run([
        str(iscc),
        f"/DStageDir={target}",
        f"/DAppVersion={ver}",
        f"/DIconFile={icon}",
        f"/O{output}",
        str(PACKAGING / "aida.iss"),
    ])
    produced = output / f"AIDA-Setup-{ver}.exe"
    return produced if produced.is_file() else None


def sign(path: Path) -> None:
    """证书走环境变量（AIDA_SIGN_CERT / AIDA_SIGN_PASSWORD），没有就跳过。"""
    cert = os.environ.get("AIDA_SIGN_CERT", "")
    if not cert:
        log(f"   （未配置 AIDA_SIGN_CERT，跳过签名：{path.name}）")
        return
    signtool = shutil.which("signtool")
    if not signtool:
        kits = Path(r"C:\Program Files (x86)\Windows Kits\10\bin")
        found = sorted(kits.glob("*/x64/signtool.exe")) if kits.is_dir() else []
        signtool = str(found[-1]) if found else None
    if not signtool:
        log(f"   （未找到 signtool，跳过签名：{path.name}）")
        return
    run([signtool, "sign", "/fd", "SHA256", "/f", cert,
         "/p", os.environ.get("AIDA_SIGN_PASSWORD", ""),
         "/tr", "http://timestamp.digicert.com", "/td", "SHA256", str(path)])


def write_manifest(archive: Path, ver: str, base_url: str) -> None:
    manifest = {
        "version": ver,
        "url": f"{base_url.rstrip('/')}/{archive.name}" if base_url else archive.name,
        "sha256": sha256(archive),
        "notes": f"AIDA {ver}",
        "mandatory": False,
    }
    (DIST / "latest.json").write_text(json.dumps(manifest, ensure_ascii=False, indent=2), encoding="utf-8")
    sums = DIST / "SHA256SUMS.txt"
    lines = []
    for path in sorted(DIST.glob("*")):
        if path.is_file() and path.name not in {"SHA256SUMS.txt"}:
            lines.append(f"{sha256(path)}  {path.name}")
    sums.write_text("\n".join(lines) + "\n", encoding="utf-8")


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--skip-frontend", action="store_true")
    parser.add_argument("--skip-backend", action="store_true")
    parser.add_argument("--skip-agent", action="store_true")
    parser.add_argument("--skip-shell", action="store_true")
    parser.add_argument("--skip-installer", action="store_true")
    parser.add_argument("--update-base-url", default="")
    args = parser.parse_args()

    DIST.mkdir(parents=True, exist_ok=True)
    BUILD.mkdir(parents=True, exist_ok=True)
    TMP.mkdir(parents=True, exist_ok=True)
    ver = version()
    log(f"AIDA 发行构建 {ver}（JAVA_HOME={JAVA_HOME}）")

    if not args.skip_frontend:
        build_frontend()
    jar = build_backend() if not args.skip_backend else ROOT / "backend" / "target" / "aida-backend.jar"
    if not jar.is_file():
        raise SystemExit("缺少 backend/target/aida-backend.jar（先跑一次完整构建）")

    runtime = (latest("runtime") if args.skip_backend else None) or BUILD / f"runtime-{STAMP}"
    if not runtime.is_dir():
        build_runtime(runtime)

    if args.skip_agent and latest("agent-dist"):
        agent_root = latest("agent-dist")
    else:
        agent_root = BUILD / f"agent-dist-{STAMP}"
        build_agent(agent_root)
    agent_dist = agent_root / "aida-agent"

    icon = make_icon()
    if args.skip_shell and latest("shell-dist"):
        shell_root = latest("shell-dist")
    else:
        shell_root = BUILD / f"shell-dist-{STAMP}"
        build_shell(shell_root, icon)
    shell_dist = shell_root / "AIDA"

    updater_root = latest("update-dist") if args.skip_shell else None
    if updater_root is None:
        updater_root = BUILD / f"update-dist-{STAMP}"
        build_updater(updater_root, icon)
    updater_dist = updater_root

    native_root = BUILD / f"native-dist-{STAMP}"
    build_native_shell(native_root, icon)

    target = stage(jar, runtime, agent_dist, shell_dist, updater_dist, native_root, ver)
    for exe in ("AIDA.exe", "AIDA.Shell.exe", "aida-agent.exe", "aida-update.exe"):
        path = target / exe if exe != "aida-agent.exe" else target / "agent" / exe
        if path.is_file():
            sign(path)

    archive = make_zip(target, ver)
    installer = None if args.skip_installer else build_installer(target, ver, icon)
    if installer:
        sign(installer)
    write_manifest(archive, ver, args.update_base_url)

    total = sum(p.stat().st_size for p in target.rglob("*") if p.is_file())
    log(f"完成：{target}（{total / 1024 / 1024:.1f} MB）")
    log(f"  更新包：{archive}（{archive.stat().st_size / 1024 / 1024:.1f} MB）")
    if installer:
        log(f"  安装包：{installer}（{installer.stat().st_size / 1024 / 1024:.1f} MB）")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
