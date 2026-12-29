@echo off
rem Reconnecte la Shield a Android Studio (debogage sans fil)
set ADB=%LOCALAPPDATA%\Android\Sdk\platform-tools\adb.exe
if not exist "%ADB%" set ADB=adb
"%ADB%" connect 192.168.1.23:5555 > "%~dp0adb-connect-report.txt" 2>&1
"%ADB%" devices >> "%~dp0adb-connect-report.txt" 2>&1
