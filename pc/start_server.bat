@echo off
chcp 65001 >nul
cd /d "%~dp0"

rem 已经在运行就直接退出（不影响已在跑的服务）
curl.exe -s -m 2 http://127.0.0.1:8090/ping 2>nul | findstr /i "pong" >nul
if not errorlevel 1 (
  echo HomeCam 服务已在运行中，无需重复启动，窗口会自动关闭。
  timeout /t 2 >nul
  exit /b 0
)

rem 本窗口只是启动器：用 pythonw 无窗口后台启动服务，关掉窗口不会停服务
set "PYW="
for %%I in (pythonw.exe) do if not "%%~$PATH:I"=="" set "PYW=%%~$PATH:I"
if not defined PYW if exist "D:\Python39\pythonw.exe" set "PYW=D:\Python39\pythonw.exe"
if defined PYW (
  start "" "%PYW%" "%~dp0homecam_server.py"
  echo HomeCam 服务已在后台启动（无窗口），本窗口会自动关闭，关掉也不影响服务。
  timeout /t 1 >nul
  exit /b 0
)

set "PYW2="
for %%I in (pyw.exe) do if not "%%~$PATH:I"=="" set "PYW2=%%~$PATH:I"
if defined PYW2 (
  start "" "%PYW2%" -3 "%~dp0homecam_server.py"
  echo HomeCam 服务已在后台启动（无窗口），本窗口会自动关闭，关掉也不影响服务。
  timeout /t 1 >nul
  exit /b 0
)

echo 未找到 pythonw.exe，请确认已安装 Python 3（安装时勾选 Add to PATH）。
timeout /t 3 >nul
exit /b 1
