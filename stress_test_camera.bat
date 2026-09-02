@echo off
:: Android Camera 5 & 6 Rapid Stress Test Script for Windows
title Camera 5 & 6 Rapid Stress Test

:: -------------------------------------------------------------
:: ADVANCED HAL TIMING CONFIGURATION
:: -------------------------------------------------------------
:: Delay in milliseconds between switches (e.g., 1000 = 1 sec, 500 = 0.5 sec)
set /a DELAY_MS=1000

:: Stream combination under test:
:: 1 = Preview Only (Single Surface)
:: 2 = Preview + JPEG Capture (Dual Surfaces)
:: 3 = Preview + Video Recording (Dual Surfaces)
:: 4 = Preview + JPEG + Video (Triple Surfaces Full Combination)
set /a STREAM_COMBO=2

:: Synchronous Switch:
:: true  = Wait for old Camera.onClosed (flush done) before opening next
:: false = Immediate open (intense async flush/configure race condition)
set SYNC_SWITCH=false
:: -------------------------------------------------------------

set /a COUNT=0

echo ==========================================================
echo   Android Camera 5 ^& 6 HAL Timing Stress Test
echo   Switch Delay  : %DELAY_MS% milliseconds
echo   Stream Combo  : %STREAM_COMBO%  (1=Prev, 2=Prev+JPEG, 3=Prev+Video, 4=All)
echo   Sync Switch   : %SYNC_SWITCH% (true=Sync, false=Async Race)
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

echo [%TIME%] --^> [STEP 1] Switching to Camera 5 (Combo:%STREAM_COMBO%, Sync:%SYNC_SWITCH%)...
adb shell am start -n com.mingjw.camera/.MainActivity ^
  --es camera_id "5" ^
  --ei preview_width 1920 ^
  --ei preview_height 1080 ^
  --ei capture_width 1920 ^
  --ei capture_height 1080 ^
  --ei stream_combo %STREAM_COMBO% ^
  --eb sync_switch %SYNC_SWITCH% >nul

:: Precise millisecond sleep via PowerShell
powershell -NoProfile -Command "Start-Sleep -Milliseconds %DELAY_MS%"

echo [%TIME%] --^> [STEP 2] Switching to Camera 6 (Combo:%STREAM_COMBO%, Sync:%SYNC_SWITCH%)...
adb shell am start -n com.mingjw.camera/.MainActivity ^
  --es camera_id "6" ^
  --ei preview_width 1920 ^
  --ei preview_height 1080 ^
  --ei capture_width 1920 ^
  --ei capture_height 1080 ^
  --ei stream_combo %STREAM_COMBO% ^
  --eb sync_switch %SYNC_SWITCH% >nul

powershell -NoProfile -Command "Start-Sleep -Milliseconds %DELAY_MS%"

goto loop
