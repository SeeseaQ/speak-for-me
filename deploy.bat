@echo off
chcp 65001 >nul
setlocal

REM ============================================================
REM  speak-for-me  build + install + STARTUP VERIFY
REM  Usage: double-click, or run  deploy.bat  from a terminal.
REM
REM  ASCII-only on purpose: .bat files with CJK text garble
REM  under some code pages.
REM
REM  Why step 5 exists: on 2026-10-05 the app built fine, passed
REM  17/17 unit tests and lint, then CRASHED INSTANTLY on the phone
REM  (inflate: missing layout_width). Nothing before this script's
REM  step 5 would have told you. So: always verify at runtime.
REM ============================================================

set "PROJ=%~dp0"
cd /d "%PROJ%"

set "JAVA_HOME=C:\Program Files\Microsoft\jdk-21.0.11.10-hotspot"
set "SDK=F:\Android\Sdk"
set "ADB=%SDK%\platform-tools\adb.exe"
set "PKG=com.speakforme.app"

echo.
echo [1/5] Building debug APK ...
call gradlew.bat assembleDebug --console=plain
if errorlevel 1 (
  echo.
  echo BUILD FAILED. Scroll up for the first error.
  pause
  exit /b 1
)

set "APK=%PROJ%app\build\outputs\apk\debug\app-debug.apk"
if not exist "%APK%" (
  echo APK not found at %APK%
  pause
  exit /b 1
)

echo.
echo [2/5] Looking for a connected phone ...
"%ADB%" devices
echo.
echo   If the list is empty: plug in the phone, unlock it,
echo   enable USB debugging, then accept the "Allow USB debugging" popup.
echo   HONOR / HUAWEI: quit Honor Suite / HiSuite first - its HDB
echo   process grabs the USB channel and adb can never see the phone.

echo.
echo [3/5] Device details (tells us Android or HarmonyOS) ...
for /f "skip=1 tokens=1" %%d in ('"%ADB%" devices') do (
  if not "%%d"=="" (
    echo   --- %%d ---
    "%ADB%" -s %%d shell getprop ro.product.manufacturer
    "%ADB%" -s %%d shell getprop ro.product.model
    "%ADB%" -s %%d shell getprop ro.build.version.release
    "%ADB%" -s %%d shell getprop ro.build.display.id
  )
)

echo.
echo [4/5] Installing ...
"%ADB%" install -r "%APK%"
if errorlevel 1 (
  echo.
  echo Install failed. Common causes:
  echo   - phone locked, or "Allow USB debugging" not accepted
  echo   - an older copy is installed with a different signature:
  echo     run   adb uninstall %PKG%   then retry
  pause
  exit /b 1
)

echo.
echo [5/5] Launching and verifying it did NOT crash ...
"%ADB%" logcat -c
"%ADB%" shell input keyevent KEYCODE_WAKEUP >nul 2>&1
"%ADB%" shell am start -n %PKG%/.MainActivity
REM give the process time to start (and to die, if it is going to)
ping -n 4 127.0.0.1 >nul

"%ADB%" shell ps -A > "%TEMP%\_sf_ps.txt" 2>nul
findstr /i "speakforme" "%TEMP%\_sf_ps.txt" >nul
if errorlevel 1 (
  echo.
  echo   *** CRASHED OR DID NOT START ***
  echo   Process "%PKG%" is not running. Crash log:
  echo   ---------------------------------------------------------
  "%ADB%" logcat -d -b crash
  echo   ---------------------------------------------------------
  echo   InflateException / "You must supply a layout_width" ?
  echo     -^> a view relies on its style for layout_width/layout_height.
  echo     -^> put layout_* directly on the view; style = visuals only.
  pause
  exit /b 1
)

echo.
echo   OK - process is alive and did not crash.
echo.
echo   NOTE: if you screenshot via adb and get an all-black ~20KB PNG,
echo   that means the SCREEN IS OFF, not that the app is broken.
echo   Check with:  adb shell dumpsys display ^| findstr "Display State"
echo.
echo All good. The app should be open on your phone now.
echo (A locked screen still has to be unlocked BY YOU - adb cannot.)
pause
