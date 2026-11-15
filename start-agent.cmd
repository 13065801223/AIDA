@echo off
rem ============================================================
rem  AIDA agent launcher  --  double-click me.
rem
rem  Runs in the FOREGROUND of this console window. No start /b,
rem  no hidden window: every log line below belongs to this window.
rem  Closing the window stops the agent.
rem
rem  Keep messages ASCII-only: a .cmd file is read with the OEM
rem  codepage (936 here), so UTF-8 Chinese turns into garbage.
rem
rem  Two things this file works around:
rem   1) .venv\Scripts\python.exe is a ~270KB venv *launcher stub*,
rem      not the interpreter. On some machines that stub runs at LOW
rem      integrity, and low integrity cannot attach windows to the
rem      desktop nor write files owned by a normal user process.
rem      The real interpreter (pyvenv.cfg -> home) stays Medium, so
rem      we run that one with PYTHONPATH pointing at the venv.
rem   2) An old agent may still hold port 8000; stop it first.
rem ============================================================
setlocal
title AIDA agent  -  keep this window open
color 07
cd /d "%~dp0agent"

echo ==========================================================
echo   AIDA agent launcher
echo   All logs below belong to THIS window.
echo   Closing this window stops the agent.
echo ==========================================================
echo.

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
echo  [1/2] Integrity of THIS process:
rem  Absolute path: if Git/msys whoami is on PATH, it rejects /groups.
rem  Only ask "is it Medium?" instead of dumping the localized line (its tail
rem  is codepage garbage and just adds noise).
"%SystemRoot%\System32\whoami.exe" /groups | findstr /i /c:"Medium Mandatory Level" >nul
if errorlevel 1 (
  echo        NOT Medium  ^<- GUI windows and file writes may fail; see docs
) else (
  echo        Medium      ^<- OK
)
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
