"""配置与密钥。

优先级（后者覆盖前者）：
  1. 内置默认值（本文件 DEFAULTS）
  2. <安装目录>/desktop.json        部署方可预置（企业分发时锁端口/更新源）
  3. <数据目录>/desktop.json        用户可改（托盘菜单「打开配置」）
  4. 环境变量                        调试/自动化测试用

密钥（JWT / 内部令牌）首次启动生成到 <数据目录>/config/secrets.json，
权限 0600（Windows 上等价于"仅当前用户"，目录本身在 %LOCALAPPDATA%）。
密钥不写日志、不进 config、不随安装包分发。
"""

from __future__ import annotations

import json
import os
import secrets
from pathlib import Path
from typing import Any

from . import paths

DEFAULTS: dict[str, Any] = {
    "version": "1.0.0",
    "serverPort": 18080,
    "agentPort": 18000,
    "window": {"width": 1280, "height": 860, "minWidth": 960, "minHeight": 640},
    "tray": {"minimizeOnClose": True},
    "autoStart": False,
    "update": {"manifestUrl": "", "channel": "stable"},
    # 小堆 + SerialGC + 只用到 C1：桌面版是"一个人用"，启动时间比峰值吞吐重要
    "backend": {"jvmArgs": ["-Xms64m", "-Xmx768m", "-XX:MaxMetaspaceSize=320m",
                            "-XX:+UseSerialGC", "-XX:TieredStopAtLevel=1"]},
    "env": {},
}


def _merge(base: dict, override: dict) -> dict:
    """两层合并：只对 dict 递归，其余（list/标量）直接替换。"""
    result = dict(base)
    for key, value in (override or {}).items():
        if isinstance(value, dict) and isinstance(result.get(key), dict):
            result[key] = _merge(result[key], value)
        else:
            result[key] = value
    return result


class Settings:
    def __init__(self, dev: bool = False):
        self.dev = dev
        self.install_dir = paths.install_dir()
        self.data_dir = paths.data_dir(dev)
        self.logs_dir = self.data_dir / "logs"
        self.config_path = self.data_dir / "desktop.json"
        self.secrets_path = self.data_dir / "config" / "secrets.json"
        self.config = self._load_config()
        self.secrets = self._load_secrets()

    # ------------------------------------------------------------------ 目录

    def ensure_dirs(self) -> None:
        for directory in (self.data_dir, self.logs_dir, self.data_dir / "config",
                          self.data_dir / "updates"):
            directory.mkdir(parents=True, exist_ok=True)

    # ------------------------------------------------------------------ 配置

    def _load_config(self) -> dict:
        config = dict(DEFAULTS)
        for candidate in (self.install_dir / "desktop.json", self.config_path):
            try:
                if candidate.is_file():
                    config = _merge(config, json.loads(candidate.read_text(encoding="utf-8")))
            except Exception:  # noqa: BLE001 - 配置坏了必须能启动，只是回到默认值
                pass
        # 环境变量覆盖（自动化测试/排障）：AIDA_DESKTOP_SERVER_PORT 之类
        if os.environ.get("AIDA_DESKTOP_SERVER_PORT"):
            config["serverPort"] = int(os.environ["AIDA_DESKTOP_SERVER_PORT"])
        if os.environ.get("AIDA_DESKTOP_AGENT_PORT"):
            config["agentPort"] = int(os.environ["AIDA_DESKTOP_AGENT_PORT"])
        return config

    def save_user_config(self) -> None:
        self.config_path.parent.mkdir(parents=True, exist_ok=True)
        self.config_path.write_text(json.dumps(self.config, ensure_ascii=False, indent=2),
                                    encoding="utf-8")

    def get(self, dotted: str, default: Any = None) -> Any:
        node: Any = self.config
        for part in dotted.split("."):
            if not isinstance(node, dict) or part not in node:
                return default
            node = node[part]
        return node

    def set(self, dotted: str, value: Any) -> None:
        parts = dotted.split(".")
        node = self.config
        for part in parts[:-1]:
            node = node.setdefault(part, {})
        node[parts[-1]] = value

    # ------------------------------------------------------------------ 密钥

    def _load_secrets(self) -> dict:
        try:
            if self.secrets_path.is_file():
                data = json.loads(self.secrets_path.read_text(encoding="utf-8"))
                if data.get("jwtSecret") and data.get("internalToken"):
                    return data
        except Exception:  # noqa: BLE001
            pass
        data = {
            "jwtSecret": secrets.token_urlsafe(36),
            "internalToken": secrets.token_urlsafe(36),
        }
        self.secrets_path.parent.mkdir(parents=True, exist_ok=True)
        self.secrets_path.write_text(json.dumps(data, indent=2), encoding="utf-8")
        try:
            os.chmod(self.secrets_path, 0o600)
        except OSError:
            pass
        return data

    # ------------------------------------------------------------------ 路径

    def backend_jar(self) -> Path:
        if self.dev:
            return self.install_dir / "backend" / "target" / "aida-backend.jar"
        return self.install_dir / "backend" / "aida-backend.jar"

    def java_exe(self) -> Path:
        if self.dev:
            java_home = os.environ.get("JAVA_HOME", "")
            if java_home:
                return Path(java_home) / "bin" / "java.exe"
            return Path("java")
        return self.install_dir / "runtime" / "bin" / "java.exe"

    def agent_command(self) -> tuple[list[str], Path]:
        """返回 (命令, 工作目录)。打包形态是 onedir 里的 aida-agent.exe。"""
        if self.dev:
            python = self.install_dir / "agent" / ".venv" / "Scripts" / "python.exe"
            return [str(python), "-m", "aida_agent"], self.install_dir / "agent"
        return [str(self.install_dir / "agent" / "aida-agent.exe")], self.install_dir / "agent"

    def frontend_index(self) -> Path:
        """前端由 Java 托管；这里只用于判断安装包是否完整。"""
        return self.install_dir / "backend" / "aida-backend.jar"
