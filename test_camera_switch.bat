@echo off
:: Android Camera 5 & 6 Dynamic Switching Test Script for Windows
title Camera 5 & 6 Toggle Test

:: Default interval in seconds between switching camera IDs
set /a INTERVAL=5

echo ==========================================================
echo   Android Camera 5 ^& 6 Toggle Test Script (Windows)
echo   Interval: %INTERVAL% seconds
echo ==========================================================

:: Check if adb is available
where adb >nul 2>nul
if %errorlevel% neq 0 (
    echo ERROR: ADB command not found! Please check your environmental variables.
    pause
    exit /b 1
)

echo.
echo [1/2] Detecting connected Android devices...
adb devices
echo.
echo [2/2] Starting test loop. (Close window or press Ctrl+C to terminate)

:loop
echo.
echo ----------------------------------------------------------
echo --^> [STEP 1] Opening Camera ID: 5 (1080P Override)
adb shell am start -n com.mingjw.camera/.MainActivity ^
  --es camera_id "5" ^
  --ei preview_width 1920 ^
  --ei preview_height 1080 ^
  --ei capture_width 1920 ^
  --ei capture_height 1080

echo Waiting for %INTERVAL% seconds to verify Camera 5...
timeout /t %INTERVAL% >nul

echo.
echo --^> [STEP 2] Opening Camera ID: 6 (1080P Override)
adb shell am start -n com.mingjw.camera/.MainActivity ^
  --es camera_id "6" ^
  --ei preview_width 1920 ^
  --ei preview_height 1080 ^
  --ei capture_width 1920 ^
  --ei capture_height 1080

echo Waiting for %INTERVAL% seconds to verify Camera 6...
timeout /t %INTERVAL% >nul

echo.
echo Cycle complete! Press any key to start the next cycle...
pause >nul
goto loop
