@echo off
rem Collects TV Notify's logs (and Android's messages about it) from the TV and, if plugged in by USB, the phone.
rem Usage: tvnotify-log.bat [TV-IP]   (default 192.168.0.5). Output: tvnotify-log.txt in this folder.
cd /d "%~dp0"
set "TV=%~1"
if "%TV%"=="" set "TV=192.168.0.5"
set "OUT=tvnotify-log.txt"
echo TV Notify log %date% %time% > "%OUT%"
echo. >> "%OUT%"
echo ===== TV %TV% ===== >> "%OUT%"
adb connect %TV%:5555 >nul 2>&1
adb -s %TV%:5555 logcat -d -v time 2>&1 | findstr /i "tvnotify" >> "%OUT%"
echo. >> "%OUT%"
echo ===== PHONE (USB) ===== >> "%OUT%"
adb -d logcat -d -v time 2>&1 | findstr /i "tvnotify" >> "%OUT%"
echo Saved %OUT%
pause
