@echo off
setlocal EnableExtensions DisableDelayedExpansion
title MyCamera AUX Camera Root Whitelist

set "MAX_PROP_LENGTH=91"
set "MY_PKG=com.mingjw.camera"
set "FALLBACK_PROP_VALUE=com.android.camera,com.mingjw.camera"
set "DEVICE_BACKUP=/data/local/tmp/aux_prop_backup.txt"
set "TMPVAL=%TEMP%\aux_camera_value.tmp"

set "MODE=unknown"
if "%~1"=="" set "MODE=grant"
if /I "%~1"=="grant" set "MODE=grant"
if /I "%~1"=="--grant" set "MODE=grant"
if /I "%~1"=="-g" set "MODE=grant"
if /I "%~1"=="restore" set "MODE=restore"
if /I "%~1"=="--restore" set "MODE=restore"
if /I "%~1"=="-r" set "MODE=restore"
if /I "%~1"=="help" goto :usage
if /I "%~1"=="--help" goto :usage
if /I "%~1"=="-h" goto :usage
if /I "%MODE%"=="unknown" goto :usage_error

where adb >nul 2>nul
if errorlevel 1 (
    echo ERROR: adb was not found in PATH.
    goto :fail
)
adb get-state >nul 2>nul
if errorlevel 1 (
    echo ERROR: no ready Android device detected by adb.
    goto :fail
)

if /I "%MODE%"=="restore" goto :restore_mode

call :getprop "vendor.camera.aux.packagelist" V1
call :getprop "persist.vendor.camera.aux.packagelist" V2
call :getprop "camera.aux.packagelist" V3

rem Reject '!' before enabling delayed expansion so values cannot be corrupted.
call :reject_bang "%V1%"
call :reject_bang "%V2%"
call :reject_bang "%V3%"

setlocal EnableDelayedExpansion

call :validate_value V1
call :validate_value V2
call :validate_value V3

call :compute_safe "!V1!" SAFE1
call :compute_safe "!V2!" SAFE2
call :compute_safe "!V3!" SAFE3

echo == MyCamera AUX camera root whitelist ==
echo Package: %MY_PKG% ^| Max property length: %MAX_PROP_LENGTH%
echo   vendor.camera.aux.packagelist
echo     current: [!V1!]
echo     write  : [!SAFE1!]
echo   persist.vendor.camera.aux.packagelist
echo     current: [!V2!]
echo     write  : [!SAFE2!]
echo   camera.aux.packagelist
echo     current: [!V3!]
echo     write  : [!SAFE3!]

rem No single/double quotes are needed inside this remote script. Values have already passed
rem strict character validation and every write is <= 91 characters.
set "REMOTE=BACKUP=%DEVICE_BACKUP%; if [ ! -f $BACKUP ]; then printf %%s\\n vendor.camera.aux.packagelist=!V1! persist.vendor.camera.aux.packagelist=!V2! camera.aux.packagelist=!V3! > $BACKUP; chmod 600 $BACKUP || exit 1; fi; setprop vendor.camera.aux.packagelist !SAFE1! || exit 1; setprop persist.vendor.camera.aux.packagelist !SAFE2! || exit 1; setprop camera.aux.packagelist !SAFE3! || exit 1"
adb shell "su 0 sh -c '!REMOTE!'"
if errorlevel 1 (
    echo ERROR: root write failed ^(su unavailable, permission denied, or setprop rejected^).
    goto :fail
)

call :verify_prop vendor.camera.aux.packagelist "!SAFE1!"
if errorlevel 1 goto :fail
call :verify_prop persist.vendor.camera.aux.packagelist "!SAFE2!"
if errorlevel 1 goto :fail
call :verify_prop camera.aux.packagelist "!SAFE3!"
if errorlevel 1 goto :fail

call :restart_cameraserver
del /q "%TMPVAL%" >nul 2>nul

echo OK: AUX whitelist applied to all three properties and cameraserver restarted.
echo      Original values are backed up at %DEVICE_BACKUP% ^(created only on first run^).
echo      To restore: "%~nx0" --restore
exit /b 0

:restore_mode
setlocal EnableDelayedExpansion
echo == Restoring original AUX camera properties from %DEVICE_BACKUP% ==
rem \"\" expands to an empty setprop argument when the backed-up value is empty.
set "RESTORE_REMOTE=BACKUP=%DEVICE_BACKUP%; [ -f $BACKUP ] || { echo backup_not_found; exit 2; }; while IFS== read -r k v; do case $k in vendor.camera.aux.packagelist|persist.vendor.camera.aux.packagelist|camera.aux.packagelist) setprop $k \"\"$v || exit 1;; esac; done < $BACKUP; rm -f $BACKUP"
adb shell "su 0 sh -c '!RESTORE_REMOTE!'"
if errorlevel 1 (
    echo ERROR: restore failed ^(root unavailable, permission denied, or backup missing^).
    goto :fail
)
call :restart_cameraserver
echo OK: original AUX properties restored and cameraserver restarted.
echo      If the backup was empty for a property, that property has been cleared.
exit /b 0

:reject_bang
if "%~1"=="" exit /b 0
set "rb_value=%~1"
if not "%rb_value%"=="%rb_value:!=%" goto :invalid_value
exit /b 0

:getprop
for /f "usebackq delims=" %%A in (`adb shell getprop %~1`) do set "%~2=%%A"
exit /b 0

:validate_value
set "vv=!%~1!"
if not defined vv exit /b 0
if not "!vv:~91!"=="" goto :invalid_value
> "%TMPVAL%" echo(!vv!
findstr /r /c:"^[A-Za-z0-9._,-]*$" "%TMPVAL%" >nul
if errorlevel 1 goto :invalid_value
exit /b 0

:compute_safe
rem Mirrors AuxCameraManager.computeSafePropValue. Result is always <= 91 characters.
set "cs_current=%~1"
set "cs_result_name=%~2"
set "cs_cur=!cs_current: =!"
set "cs_done="

if "!cs_cur:~91!"=="" (
    set "cs_list=,!cs_cur!,"
    call set "cs_no_pkg=%%cs_list:,com.mingjw.camera,=%%"
    if not "!cs_no_pkg!"=="!cs_list!" (
        set "!cs_result_name!=!cs_cur!"
        set "cs_done=1"
    )
)
if defined cs_done exit /b 0

set "cs_tokens="
if defined cs_cur (
    for %%T in (!cs_cur!) do (
        set "cs_t=%%T"
        if defined cs_t (
            set "cs_list=,!cs_tokens!,"
            call set "cs_replaced=%%cs_list:,%%T,=%%"
            if "!cs_replaced!"=="!cs_list!" (
                if defined cs_tokens (set "cs_tokens=!cs_tokens!,%%T") else set "cs_tokens=%%T"
            )
        )
    )
)

set "cs_list=,!cs_tokens!,"
call set "cs_no_pkg=%%cs_list:,com.mingjw.camera,=%%"
if "!cs_no_pkg!"=="!cs_list!" (
    if defined cs_tokens (set "cs_candidate=!cs_tokens!,com.mingjw.camera") else set "cs_candidate=com.mingjw.camera"
) else (
    set "cs_candidate=!cs_tokens!"
)
if "!cs_candidate:~91!"=="" (
    set "!cs_result_name!=!cs_candidate!"
    exit /b 0
)

set "cs_pruned="
for %%T in (!cs_tokens!) do (
    set "cs_t=%%T"
    if /I not "!cs_t!"=="com.mingjw.camera" (
        set "cs_keep="
        if not "!cs_t:android.camera=!"=="!cs_t!" set "cs_keep=1"
        if not "!cs_t:snapcam=!"=="!cs_t!" set "cs_keep=1"
        if defined cs_keep (
            if defined cs_pruned (set "cs_pruned=!cs_pruned!,!cs_t!") else set "cs_pruned=!cs_t!"
        )
    )
)
if defined cs_pruned (set "cs_candidate=!cs_pruned!,com.mingjw.camera") else set "cs_candidate=com.mingjw.camera"
if "!cs_candidate:~91!"=="" (
    set "!cs_result_name!=!cs_candidate!"
) else (
    set "!cs_result_name!=!FALLBACK_PROP_VALUE!"
)
exit /b 0

:verify_prop
set "vp_key=%~1"
set "vp_expected=%~2"
set "vp_actual="
for /f "usebackq delims=" %%A in (`adb shell getprop %vp_key%`) do set "vp_actual=%%A"
if not "!vp_actual!"=="!vp_expected!" (
    echo ERROR: verification failed for !vp_key!
    echo        expected: !vp_expected!
    echo        actual  : !vp_actual!
    exit /b 1
)
exit /b 0

:restart_cameraserver
rem Feed pkill through stdin so "cameraserver" is absent from su/sh argv and does not self-match.
(echo pkill -f cameraserver ^|^| killall cameraserver) | adb shell "su 0 sh" >nul 2>&1
if not errorlevel 1 exit /b 0
rem Fallback for adb builds that do not forward stdin in command mode.
adb shell "su 0 sh -c 'pkill -f cameraserver || killall cameraserver'" >nul 2>&1
exit /b 0

:invalid_value
echo ERROR: AUX property values must contain only ASCII letters, digits, '.', '_', ',', '-' and be at most 91 characters.
echo        Refusing unsafe or oversized remote shell input.
goto :fail

:usage
echo Usage: %~nx0 [grant ^| --restore]
echo   grant     Apply the safe AUX whitelist with root ^(default^).
echo   --restore Restore the first values backed up on the device.
exit /b 0

:usage_error
echo ERROR: unknown option "%~1"
echo Usage: %~nx0 [grant ^| --restore]
exit /b 2

:fail
del /q "%TMPVAL%" >nul 2>nul
exit /b 1