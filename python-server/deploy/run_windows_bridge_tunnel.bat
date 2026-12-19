@echo off
setlocal enabledelayedexpansion

title Quant Bot — Exness MT5 Live Bridge & Cloudflare Tunnel (24/7)

REM Di chuyển về thư mục gốc bot_trade
cd /d "%~dp0.."

if "%QUANT_HOST%"=="" set "QUANT_HOST=127.0.0.1"
if "%QUANT_PORT%"=="" set "QUANT_PORT=8080"

REM Nạp QUANT_SERVER_TOKEN từ file .env nếu chưa có trong biến môi trường hệ thống
if "%QUANT_SERVER_TOKEN%"=="" if exist ".env" (
    for /f "usebackq tokens=1,* delims==" %%A in (".env") do (
        if /i "%%A"=="QUANT_SERVER_TOKEN" set "QUANT_SERVER_TOKEN=%%B"
    )
)

echo =========================================================================
echo   QUANT BOT 24/7 — EXNESS MT5 LIVE BRIDGE + CLOUDFLARE TUNNEL
echo =========================================================================
echo.

if "%QUANT_SERVER_TOKEN%"=="" (
    echo [CANH BAO BAO MAT] Ban CHUA thiet lap bien moi truong QUANT_SERVER_TOKEN!
    echo Khi mo Cloudflare Tunnel ra Internet, BAT BUOC phai co Token bao ve API.
    echo.
    set /p "QUANT_SERVER_TOKEN=Nhap QUANT_SERVER_TOKEN bi mat ngay bay gio (de trong de thoat): "
    if "!QUANT_SERVER_TOKEN!"=="" (
        echo [HUY] Vui long dat QUANT_SERVER_TOKEN trong file .env hoac bien moi truong Windows roi chay lai.
        pause
        exit /b 1
    )
)

REM Tim trinh thong dich Python phu hop (khong hardcode ten user)
set "PYTHON_EXE="
if exist ".venv\Scripts\python.exe" set "PYTHON_EXE=.venv\Scripts\python.exe"
if "%PYTHON_EXE%"=="" if exist "%LOCALAPPDATA%\Python\bin\python.exe" set "PYTHON_EXE=%LOCALAPPDATA%\Python\bin\python.exe"
if "%PYTHON_EXE%"=="" (
    where python >nul 2>nul
    if !errorlevel! equ 0 set "PYTHON_EXE=python"
)

if "%PYTHON_EXE%"=="" (
    echo [LOI] Khong tim thay Python trong PATH hoac .venv! Vui long cai dat Python 3.11+.
    pause
    exit /b 1
)

echo [1/2] Python su dung : %PYTHON_EXE%
echo [1/2] Dia chi noi bo : http://%QUANT_HOST%:%QUANT_PORT%
echo [1/2] Bao mat Token  : DA BAT (X-Quant-Token / Authorization: Bearer)
echo.
echo [Luu y Exness MT5]: Hay mo san phan mem Exness MetaTrader 5 Desktop (terminal64.exe),
echo                     dang nhap tai khoan va bat nut "Algo Trading" mau xanh!
echo.

where cloudflared >nul 2>nul
if %errorlevel% equ 0 (
    echo [2/2] Dang khoi dong Quant Bot Headless Server trong cua so rieng...
    start "Quant Bot Headless Server (Port %QUANT_PORT%)" cmd /k "cd /d ""%CD%"" && set QUANT_HOST=%QUANT_HOST% && set QUANT_PORT=%QUANT_PORT% && set QUANT_SERVER_TOKEN=%QUANT_SERVER_TOKEN% && ""%PYTHON_EXE%"" server_headless.py"
    timeout /t 3 /nobreak >nul
    echo [2/2] Dang mo Cloudflare Tunnel HTTPS mien phi toi http://127.0.0.1:%QUANT_PORT% ...
    echo       Copy duong link https://*.trycloudflare.com hien ra ben duoi va dan vao App Android!
    echo.
    cloudflared tunnel --url http://127.0.0.1:%QUANT_PORT%
) else (
    echo [THONG BAO] Chua cai dat 'cloudflared'. Ban co the cai nhanh mien phi bang lenh:
    echo             winget install Cloudflare.cloudflared
    echo.
    echo [2/2] Dang chay truc tiep Quant Bot Headless Server tai http://%QUANT_HOST%:%QUANT_PORT% ...
    "%PYTHON_EXE%" server_headless.py --host "%QUANT_HOST%" --port "%QUANT_PORT%"
)

endlocal
