@echo off
rem Lance la batterie de tests DLNA de ScreenCast (voir dlna-test.ps1)
cd /d "%~dp0"
powershell -NoProfile -ExecutionPolicy Bypass -File "%~dp0dlna-test.ps1"
