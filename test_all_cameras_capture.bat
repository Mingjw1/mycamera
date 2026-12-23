@echo off
setlocal
echo ==========================================================
echo   MyCamera All-Cameras ^& All-Resolutions Test Suite
echo ==========================================================

python tools\test_all_cameras_capture.py %*

echo.
echo Test execution completed.
endlocal
