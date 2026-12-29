@echo off
rem Test de lecture DLNA de ScreenCast
cd /d "%~dp0"
powershell -NoProfile -ExecutionPolicy Bypass -File "%~dp0dlna-playback-test.ps1"
