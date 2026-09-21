@echo off
:: Android Camera 5 & 6 Single Stream Stress Test Script (Windows)
title Camera 5 & 6 Single Stream Stress Test

:: -------------------------------------------------------------
:: ADVANCED CONFIGURATION
:: -------------------------------------------------------------
:: Delay in milliseconds between switches (e.g. 200 = 0.2s)
set /a DELAY_MS=200

:: Synchronous Switch:
:: true  = Wait for old Camera.onClosed (flush done) before opening next
:: false = Immediate open (intense async flush/configure race condition)
set SYNC_SWITCH=false
:: -------------------------------------------------------------

set /a COUNT=0

echo ==========================================================
echo   Android Camera 5 ^& 6 Single Stream (YUV/RAW) Stress Test
echo   Delay        : %DELAY_MS% milliseconds
echo   Sync Switch  : %SYNC_SWITCH% (true=Sync, false=Async Race)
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

:: Camera 5 (Targeting 176x144 YCBCR_P010, combo = 7)
echo [%TIME%] --^> [STEP 1] Switching to Camera 5 (176x144 YCBCR_P010, No Preview)...
adb shell am start -n com.mingjw.camera/.MainActivity ^
  --es camera_id "5" ^
  --ei preview_width 176 ^
  --ei preview_height 144 ^
  --ei capture_width 176 ^
  --ei capture_height 144 ^
  --ei stream_combo 7 ^
  --ez sync_switch %SYNC_SWITCH% >nul

powershell -NoProfile -Command "Start-Sleep -Milliseconds %DELAY_MS%"

:: Camera 6 (Targeting 4096x3072 RAW16, combo = 5)
echo [%TIME%] --^> [STEP 2] Switching to Camera 6 (4096x3072 RAW_SENSOR, No Preview)...
adb shell am start -n com.mingjw.camera/.MainActivity ^
  --es camera_id "6" ^
  --ei preview_width 4096 ^
  --ei preview_height 3072 ^
  --ei capture_width 4096 ^
  --ei capture_height 3072 ^
  --ei stream_combo 5 ^
  --ez sync_switch %SYNC_SWITCH% >nul

powershell -NoProfile -Command "Start-Sleep -Milliseconds %DELAY_MS%"

goto loop
