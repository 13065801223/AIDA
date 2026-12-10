"""启动入口：python -m aida_agent

不用 `uvicorn aida_agent.main:app` 直接起，是为了在启动前校验监听地址——
必须显式配置 AIDA_AGENT_HOST，避免误绑 0.0.0.0 把内部服务暴露到局域网。
"""

from __future__ import annotations

import asyncio
import sys

import uvicorn

from .config import settings
from .main import app


def main(argv: list[str] | None = None) -> None:
    args = list(sys.argv[1:] if argv is None else argv)
    if args and args[0] == "--acp":
        # 打包版入口：aida-agent.exe --acp --channel WECHAT --peer <id>
        from .acp_server import main as acp_main

        asyncio.run(acp_main(args[1:]))
        return
    if not settings.host:
        sys.exit(
            "未配置 AIDA_AGENT_HOST（应为回环地址），拒绝启动。"
            "开发环境在仓库根 .env 里设置，参考 .env.example。"
        )
    uvicorn.run(
        app,
        host=settings.host,
        port=settings.port,
        log_level=settings.log_level.lower(),
        access_log=False,
    )


if __name__ == "__main__":
    main()
