"""PyInstaller 入口：agent（onedir）。

为什么单独一个入口文件：PyInstaller 需要一个真实脚本作为 __main__，
而 aida_agent 是包；这里只做转发，保证打包后与 `python -m aida_agent` 同一条路径。
"""

from aida_agent.__main__ import main

if __name__ == "__main__":
    main()
