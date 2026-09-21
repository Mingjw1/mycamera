@echo off
:: Android Camera 5 & 6 VTS-like Rapid Session Switching Stress Test (Windows)
title VTS Rapid Session Stress Test

echo ==========================================================
echo   Android Camera 5 ^& 6 VTS Rapid Session Stress Test
echo   (Single Open, Continuous Session Reconfiguration)
echo ==========================================================

where adb >nul 2>nul
if %errorlevel% neq 0 (
    echo ERROR: ADB command not found!
    pause
    exit /b 1
)

echo Checking connected devices...
adb devices
echo.

:menu
echo Select Camera to Test:
echo [5] Test Camera 5 (ToF/Depth - YUV/P010 combinations)
echo [6] Test Camera 6 (Bypass Macro/Sensor - RAW16/YUV combinations)
echo [q] Exit
set /p CHOICE="Enter choice (5/6/q): "

if "%CHOICE%"=="5" (
    set TARGET_CAM=5
    goto run
)
if "%CHOICE%"=="6" (
    set TARGET_CAM=6
    goto run
)
if "%CHOICE%"=="q" goto :eof
goto menu

:run
echo.
echo [*] Triggering VTS Session Stress Test for Camera %TARGET_CAM%...
echo [*] App will open Camera %TARGET_CAM% once, then rapidly switch sessions in-app!
echo.

:: Clear previous logs
adb logcat -c

:: Start MainActivity with run_vts_stress=true
adb shell am start -n com.mingjw.camera/.MainActivity ^
  --es camera_id "%TARGET_CAM%" ^
  --ez run_vts_stress true >nul

echo.
echo [+] Stress engine successfully started on device.
echo [*] Monitoring real-time VTS results from logcat (Press Ctrl+C to stop)...
echo --------------------------------------------------------------------------
echo.

:: Monitor live logs in console
adb logcat -v time | findstr /i /C:"VtsTester" /C:"MtkCam" /C:"MtkCamStream"

pause
