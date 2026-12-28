@echo off
setlocal EnableExtensions

echo === Nova (com.skyagent) - Chunk 1 Start Script ===

REM 1. Check Java availability
where java >nul 2>nul
if errorlevel 1 (
    echo [ERROR] Java was not found in PATH. Install JDK 17 and configure JAVA_HOME.
    exit /b 1
)
if defined JAVA_HOME (
    echo [OK] JAVA_HOME=%JAVA_HOME%
) else (
    echo [WARN] JAVA_HOME is not set. Proceeding with PATH java.
)

REM 2. Check Android SDK configuration
set "SDK_DIR=%ANDROID_HOME%"
if not defined SDK_DIR set "SDK_DIR=%ANDROID_SDK_ROOT%"
if not defined SDK_DIR if exist "%LOCALAPPDATA%\Android\Sdk" set "SDK_DIR=%LOCALAPPDATA%\Android\Sdk"
if not defined SDK_DIR (
    echo [ERROR] Android SDK not found. Set ANDROID_HOME or ANDROID_SDK_ROOT.
    exit /b 1
)
echo [OK] Android SDK=%SDK_DIR%

REM 3. Check ADB availability
set "ADB_BIN=adb"
where adb >nul 2>nul
if errorlevel 1 (
    if exist "%SDK_DIR%\platform-tools\adb.exe" (
        set "ADB_BIN=%SDK_DIR%\platform-tools\adb.exe"
    ) else (
        echo [ERROR] adb was not found in PATH or %SDK_DIR%\platform-tools.
        exit /b 1
    )
)
echo [OK] ADB=%ADB_BIN%

REM 4. Check connected Android device
set "DEVICE_FOUND="
for /f "skip=1 tokens=1,2" %%A in ('"%ADB_BIN%" devices') do (
    if "%%B"=="device" set "DEVICE_FOUND=%%A"
)
if not defined DEVICE_FOUND (
    echo [ERROR] No authorized Android device connected.
    echo Connect an ARM64 Android 11+ phone with USB debugging enabled and try again.
    exit /b 1
)
echo [OK] Connected device: %DEVICE_FOUND%

REM 5. Build debug APK
if not exist "%~dp0gradlew.bat" (
    echo [ERROR] gradlew.bat not found in project root.
    exit /b 1
)
echo Building debug APK...
call "%~dp0gradlew.bat" assembleDebug
if errorlevel 1 (
    echo [ERROR] Gradle assembleDebug failed.
    exit /b 1
)

set "DEBUG_APK=%~dp0app\build\outputs\apk\debug\app-debug.apk"
if not exist "%DEBUG_APK%" (
    echo [ERROR] Expected debug APK not found: %DEBUG_APK%
    exit /b 1
)

REM 6. Install debug APK
echo Installing debug APK...
"%ADB_BIN%" -s "%DEVICE_FOUND%" install -r "%DEBUG_APK%"
if errorlevel 1 (
    echo [ERROR] adb install failed.
    exit /b 1
)

REM 7. Launch MainActivity
echo Launching com.skyagent/.MainActivity...
"%ADB_BIN%" -s "%DEVICE_FOUND%" shell am start -n com.skyagent/.MainActivity
if errorlevel 1 (
    echo [ERROR] Failed to launch MainActivity.
    exit /b 1
)

echo.
echo [DONE] Nova debug app launched.
echo NOTE: Accessibility permission MUST be enabled manually:
echo   Settings ^> Accessibility ^> Nova Accessibility Service ^> On
endlocal
