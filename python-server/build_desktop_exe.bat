@echo off
chcp 65001 >nul
cd /d "%~dp0"
echo ===================================================================
echo   BIEN DICH NATIVE WINDOWS APP: BinanceQuantTerminal.exe (CHROME)
echo ===================================================================

set "CSC_EXE=C:\Windows\Microsoft.NET\Framework64\v4.0.30319\csc.exe"
if not exist "%CSC_EXE%" set "CSC_EXE=C:\Windows\Microsoft.NET\Framework\v4.0.30319\csc.exe"

"%CSC_EXE%" /nologo /target:winexe /optimize+ ^
    /out:"%~dp0BinanceQuantTerminal.exe" ^
    /win32icon:"%~dp0data\quant_app.ico" ^
    /reference:System.dll ^
    /reference:System.Drawing.dll ^
    /reference:System.Windows.Forms.dll ^
    "%~dp0data\BinanceQuantLauncher.cs"

if %ERRORLEVEL% EQU 0 (
    echo [THANH CONG] Da tao file: %~dp0BinanceQuantTerminal.exe
) else (
    echo [LOI] Khong the bien dich BinanceQuantTerminal.exe
)
