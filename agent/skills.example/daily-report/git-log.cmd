@echo off
REM 取指定日期（默认今天）的 git 提交，供 daily-report 技能使用。
REM 用法： git-log.cmd [YYYY-MM-DD]
setlocal
set "SINCE=%~1"
if "%SINCE%"=="" set "SINCE=%DATE%"
git log --since="%SINCE% 00:00" --pretty=format:"%%h %%s" --no-merges
endlocal
