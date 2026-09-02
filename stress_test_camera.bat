@echo off
:: Android Camera 5 & 6 Rapid Stress Test Script for Windows
title Camera 5 & 6 Rapid Stress Test

:: Default switch delay in milliseconds (e.g. 1000 = 1 second, 500 = 0.5 second)
set /a DELAY_MS=1000
set /a COUNT=0

echo ==========================================================
echo   Android Camera 5 ^& 6 Rapid Stress Test (Windows)
echo   Switch Delay: %DELAY_MS% milliseconds
echo   Press [Ctrl+C] to stop the stress test at any time.
echo ==========================================================

:: Check if adb is available
where adb >nul 2>nul
if %errorlevel% neq 0 (
    echo ERROR: ADB command not found!
    pause
    exit /b 1
)

echo.
echo Checking devices...
adb devices
echo.
echo Starting continuous stress test loop...
echo.

:loop
set /a COUNT+=1
echo ==========================================================
echo   STRESS TEST CYCLE #%COUNT%  (Timestamp: %TIME%)
echo ==========================================================

echo [%TIME%] --^> [STEP 1] Switching to Camera 5...
adb shell am start -n com.mingjw.camera/.MainActivity ^
  --es camera_id "5" ^
  --ei preview_width 1920 ^
  --ei preview_height 1080 ^
  --ei capture_width 1920 ^
  --ei capture_height 1080 >nul

:: Precise millisecond sleep via PowerShell
powershell -NoProfile -Command "Start-Sleep -Milliseconds %DELAY_MS%"

echo [%TIME%] --^> [STEP 2] Switching to Camera 6...
adb shell am start -n com.mingjw.camera/.MainActivity ^
  --es camera_id "6" ^
  --ei preview_width 1920 ^
  --ei preview_height 1080 ^
  --ei capture_width 1920 ^
  --ei capture_height 1080 >nul

powershell -NoProfile -Command "Start-Sleep -Milliseconds %DELAY_MS%"

goto loop
