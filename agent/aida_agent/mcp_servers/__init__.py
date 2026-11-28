"""内置 MCP 连接器。

这些是随 agent 一起发布的"薄封装"server，由保留名 ``@aida/<name>`` 启动
（见 ``mcp/config.py::_resolve_argv``）：agent 用**自己的解释器**跑
``-m aida_agent.mcp_servers.<name>``，所以模板里不用写死任何机器路径。

存在意义：有些服务只有"第三方包 + GitHub"这一条安装路，而国内网络经常拉不下来，
包的依赖矩阵也可能已经断裂。把它们降级成两个 REST 接口 + 120 行协议代码，
用户只需要填一个 Key。
"""

from __future__ import annotations

AVAILABLE = ("bocha",)
