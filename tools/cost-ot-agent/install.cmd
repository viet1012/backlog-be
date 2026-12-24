@echo off
setlocal EnableExtensions
title Cai Cost OT agent

rem =========================================================
rem Cai Cost OT agent tren may Windows chay Docker (backlog_be_container):
rem   1. Chep agent.js + start-agent.cmd vao %AGENT_DIR%
rem   2. Tao task "CostOT-Agent" chay khi dang nhap (cung tai khoan co quyen vao share)
rem   3. Chay agent ngay, kiem tra http://127.0.0.1:9110/health
rem Chay lai file nay de cap nhat agent.js (agent cu duoc tat truoc).
rem =========================================================

set "AGENT_DIR=D:\Viet\Backlog\cost-ot-agent"
set "TASK=CostOT-Agent"

where node >nul 2>nul
if errorlevel 1 (
    echo Khong thay node.exe trong PATH - can cai Node.js.
    goto :fail
)

if not exist "%AGENT_DIR%" mkdir "%AGENT_DIR%"
copy /y "%~dp0agent.js" "%AGENT_DIR%\agent.js" >nul || goto :fail
copy /y "%~dp0start-agent.cmd" "%AGENT_DIR%\start-agent.cmd" >nul || goto :fail
echo OK: da chep agent vao %AGENT_DIR%

rem Tat agent cu (neu co) de chay ban moi
for /f "tokens=5" %%p in ('netstat -ano ^| findstr /R /C:"127.0.0.1:9110 .*LISTENING"') do taskkill /PID %%p /F >nul 2>nul

rem Tu chay khi dang nhap: task ONLOGON (can admin); khong co quyen admin thi dung thu muc Startup cua user
set "STARTUP_LINK=%APPDATA%\Microsoft\Windows\Start Menu\Programs\Startup\CostOT-Agent.cmd"
schtasks /Create /TN "%TASK%" /SC ONLOGON /RU "%USERDOMAIN%\%USERNAME%" /IT /TR "%AGENT_DIR%\start-agent.cmd" /F >nul 2>nul
if errorlevel 1 (
    > "%STARTUP_LINK%" echo @call "%AGENT_DIR%\start-agent.cmd"
    if exist "%STARTUP_LINK%" (
        echo OK: tu chay khi %USERNAME% dang nhap ^(Startup: CostOT-Agent.cmd^)
    ) else (
        echo [CANH BAO] Khong cai duoc tu chay - sau khi khoi dong lai may phai chay "%AGENT_DIR%\start-agent.cmd".
    )
) else (
    if exist "%STARTUP_LINK%" del "%STARTUP_LINK%"
    echo OK: task "%TASK%" chay khi %USERNAME% dang nhap
)

call "%AGENT_DIR%\start-agent.cmd"
rem cho agent khoi dong (~2s); khong dung timeout vi loi khi khong co cua so tuong tac
ping -n 3 127.0.0.1 >nul

curl -s -m 5 http://127.0.0.1:9110/health
if errorlevel 1 (
    echo.
    echo Agent chua tra loi - xem "%AGENT_DIR%\agent.log"
    goto :fail
)
echo.
echo DONE
pause
exit /b 0

:fail
echo ******** THAT BAI ********
pause
exit /b 1
