@echo off
setlocal EnableExtensions

echo === Nova (com.skyagent) - Stop Script ===

set "ADB_BIN=adb"
where adb >nul 2>nul
if errorlevel 1 (
    if defined ANDROID_HOME if exist "%ANDROID_HOME%\platform-tools\adb.exe" (
        set "ADB_BIN=%ANDROID_HOME%\platform-tools\adb.exe"
    ) else if exist "%LOCALAPPDATA%\Android\Sdk\platform-tools\adb.exe" (
        set "ADB_BIN=%LOCALAPPDATA%\Android\Sdk\platform-tools\adb.exe"
    ) else (
        echo [ERROR] adb was not found.
        exit /b 1
    )
)

"%ADB_BIN%" shell am force-stop com.skyagent
if errorlevel 1 (
    echo [ERROR] Failed to force-stop com.skyagent. Check device connection.
    exit /b 1
)

echo [OK] Stopped com.skyagent.
endlocal
