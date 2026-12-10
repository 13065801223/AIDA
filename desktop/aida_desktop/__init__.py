"""AIDA 桌面端：启动器 + 窗口壳 + 更新器。

三个进程的角色（docs/RUN.md 的进程编排契约）：
  AIDA.exe        拉起方：挑端口、起 Java/Python、等健康检查、退出时回收
  Java backend    业务与治理（SQLite 单文件、进程内 TaskBus）
  Python agent    一次 run 内的智能决策（SQLite checkpoint、内嵌 Qdrant）

壳只做窗口与托盘，不承载业务；前端静态资源由 Java 托管，同源请求。
"""

__version__ = "1.0.0"
