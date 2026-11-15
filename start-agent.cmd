@echo off
rem ============================================================
rem  AIDA agent launcher  (double-click me)
rem
rem  Two things this file works around:
rem
rem  1) .venv\Scripts\python.exe is a ~270KB venv *launcher stub*,
rem     not the interpreter. On some machines that stub gets run at
rem     LOW integrity, and low integrity cannot attach windows to
rem     the desktop nor write files owned by a normal user process.
rem     The real interpreter (pyvenv.cfg -> home) stays Medium, so
rem     we run that one with PYTHONPATH pointing at the venv.
rem
rem  2) An old agent may still hold port 8000. We stop it first.
rem
rem  Everything is done with built-in commands on purpose: this
rem  file must work on its own, without any helper script.
rem ============================================================
setlocal
cd /d "%~dp0agent"

rem ---- 1) pick interpreter -------------------------------------------------
rem  Do not put these sets inside one bracket block: %VAR% is expanded when
rem  the whole block is parsed, so a value set inside the block is not usable
rem  by a later command in the same block.
set "PYHOME="
if exist ".venv\pyvenv.cfg" for /f "tokens=1,* delims==" %%A in ('findstr /b /c:"home" ".venv\pyvenv.cfg"') do set "PYHOME=%%B"
if defined PYHOME set "PYHOME=%PYHOME:~1%"

set "PY=.venv\Scripts\python.exe"
set "PYTHONPATH="
if exist "%PYHOME%\python.exe" (
  set "PY=%PYHOME%\python.exe"
  set "PYTHONPATH=%CD%;%CD%\.venv\Lib\site-packages"
)

if not exist "%PY%" (
  echo [ERROR] no python interpreter found
  echo         looked for .venv\Scripts\python.exe and the base install in pyvenv.cfg
  echo Press any key to close this window...
  pause >nul
  exit /b 1
)

echo ==========================================================
echo  [1/2] Interpreter
echo        %PY%
if defined PYTHONPATH echo        PYTHONPATH=%PYTHONPATH%
echo  [1/2] Integrity of THIS process ^(want Medium^):
rem  用绝对路径：PATH 里若混进 Git/msys 的 whoami，参数不认（会报 extra operand）
"%SystemRoot%\System32\whoami.exe" /groups | findstr /i "Mandatory"
echo.

rem ---- 2) free port 8000, then start ---------------------------------------
echo ==========================================================
echo  [2/2] Freeing port 8000
set "FOUND="
for /f "tokens=5" %%P in ('netstat -ano ^| findstr /c:":8000 " ^| findstr /c:"LISTENING"') do (
  echo        stopping old listener PID %%P
  taskkill /F /T /PID %%P >nul 2>&1
  set "FOUND=1"
)
if not defined FOUND echo        port 8000 was already free
echo.

echo ==========================================================
echo   AIDA agent
echo   dir : %CD%
echo   Stop: close this window (or press CTRL+C)
echo ==========================================================
echo.

"%PY%" -m aida_agent

echo.
echo [agent exited, code %ERRORLEVEL%]  Window kept open so you can read the log.
echo Press any key to close this window...
pause >nul
