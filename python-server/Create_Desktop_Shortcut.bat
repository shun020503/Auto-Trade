@echo off
chcp 65001 >nul
cd /d "%~dp0"
echo ===================================================================
echo   TAO BIEU TUONG (SHORTCUT) BINANCE QUANT TERMINAL TREN DESKTOP
echo ===================================================================

powershell -NoProfile -ExecutionPolicy Bypass -Command ^
  "$ws = New-Object -ComObject WScript.Shell; " ^
  "$desktop = [Environment]::GetFolderPath('Desktop'); " ^
  "$lnkPath = Join-Path $desktop 'Binance Quant Terminal.lnk'; " ^
  "$exePath = Join-Path '%~dp0' 'BinanceQuantTerminal.exe'; " ^
  "$icoPath = Join-Path '%~dp0' 'data\quant_app.ico'; " ^
  "$s = $ws.CreateShortcut($lnkPath); " ^
  "$s.TargetPath = $exePath; " ^
  "$s.Arguments = ''; " ^
  "$s.WorkingDirectory = '%~dp0'; " ^
  "$s.Description = 'Binance Futures & Spot Quant Trading Desktop App (Google Chrome Platform)'; " ^
  "if (Test-Path $icoPath) { $s.IconLocation = $icoPath + ',0' } else { $s.IconLocation = $exePath + ',0' }; " ^
  "$s.Save(); " ^
  "Write-Host ('[THANH CONG] Da tao Shortcut .EXE tai: ' + $lnkPath) -ForegroundColor Green;"
