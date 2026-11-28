"""MCP 客户端异常。单独成模块，避免 stdio / http 两个实现互相 import。"""

from __future__ import annotations


class McpError(RuntimeError):
    """协议级错误：server 返回 error、连接已断、请求超时。"""
