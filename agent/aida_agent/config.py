"""运行期配置：全部来自环境变量 / .env，代码里不写任何地址、端口、密钥。

环境变量前缀 `AIDA_AGENT_`，读取顺序：
1. 真实环境变量
2. 仓库根 `.env`（开发时从 agent/ 启动，路径 ../.env）
3. agent/.env（可选，本地覆盖）
"""

from __future__ import annotations

from pydantic_settings import BaseSettings, SettingsConfigDict


class Settings(BaseSettings):
    model_config = SettingsConfigDict(
        env_prefix="AIDA_AGENT_",
        env_file=("../.env", ".env"),
        env_file_encoding="utf-8",
        extra="ignore",
    )

    app_name: str = "aida-agent"
    version: str = "0.1.0-m0"

    # 监听地址与端口：必须由 AIDA_AGENT_HOST / AIDA_AGENT_PORT 下发。
    # 这是唯一对外暴露面（且必须是回环），所以不提供代码内默认值，缺配置直接拒绝启动。
    host: str = ""
    port: int = 8000

    # backend -> agent 的内部凭证，长度 >= 32，两端必须一致。
    internal_token: str = ""

    log_level: str = "INFO"

    # 回显节奏：每字符间隔（毫秒）
    echo_char_delay_ms: int = 100
    # 回显文本（M0 固定 pong，用于验证链路）
    echo_text: str = "pong"


settings = Settings()
