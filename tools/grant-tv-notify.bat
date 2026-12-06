@echo off
setlocal EnableDelayedExpansion
rem TV Notify helper: installs the newest TVNotify APK from this folder on the TV (if there is one)
rem and grants the overlay permission + battery exemption that Android TV hides from its settings.
rem Usage: grant-tv-notify.bat [TV-IP]   (default 192.168.0.2)
cd /d "%~dp0"
set "TV=%~1"
if "%TV%"=="" set "TV=192.168.0.2"
set "DEV=%TV%:5555"
set "PKG=com.israk.tvnotify"

echo Connecting to the TV at %TV% ...
adb connect %DEV%
adb -s %DEV% get-state >nul 2>&1
if errorlevel 1 (
  echo.
  echo Could not reach the TV. Check that USB/network debugging is on and accept the prompt on the TV.
  pause
  exit /b 1
)

set "APK="
for /f "delims=" %%f in ('dir /b /o-d "TVNotify-v*.apk" 2^>nul') do if not defined APK set "APK=%%f"
if defined APK (
  echo Installing !APK! ...
  adb -s %DEV% install -r "!APK!"
)

echo Allowing TV Notify to draw toasts over other apps ...
adb -s %DEV% shell appops set %PKG% SYSTEM_ALERT_WINDOW allow
echo Keeping the receiver out of battery optimization ...
adb -s %DEV% shell dumpsys deviceidle whitelist +%PKG%
echo Starting the receiver ...
adb -s %DEV% shell am start -n %PKG%/.LauncherActivity >nul

echo.
echo Overlay permission now:
adb -s %DEV% shell appops get %PKG% SYSTEM_ALERT_WINDOW
echo.
echo Done. Pair your phone by scanning the QR code shown on the TV.
pause
