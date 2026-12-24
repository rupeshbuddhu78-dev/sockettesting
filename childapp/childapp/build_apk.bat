@echo off
REM APK Build Script for ChildApp v54 (Windows)

echo ==========================================
echo ChildApp v54 - APK Build Script
echo ==========================================
echo.

REM Check if we're in the right directory
if not exist "gradlew.bat" (
    echo ERROR: gradlew.bat not found!
    echo Please run this script from the project root directory:
    echo   cd \path\to\childapp\childapp\childapp
    pause
    exit /b 1
)

REM Check if local.properties exists
if not exist "local.properties" (
    echo WARNING: local.properties not found!
    echo.
    echo Creating local.properties from template...
    copy local.properties.example local.properties
    echo.
    echo IMPORTANT: Edit local.properties and add your keystore passwords!
    echo File: %CD%\local.properties
    echo.
    pause
)

echo.
echo Building options:
echo 1. Build Release APK ^(signed^)
echo 2. Build Debug APK ^(for testing^)
echo 3. Clean build
echo 4. Exit
echo.

set /p choice="Choose option (1-4): "

if "%choice%"=="1" goto build_release
if "%choice%"=="2" goto build_debug
if "%choice%"=="3" goto clean
if "%choice%"=="4" goto exit
echo Invalid option!
goto end

:build_release
echo.
echo Building Release APK...
echo.
call gradlew.bat clean assembleRelease

if %ERRORLEVEL% EQU 0 (
    echo.
    echo ==========================================
    echo BUILD SUCCESSFUL!
    echo ==========================================
    echo.
    echo APK Location:
    echo   app\build\outputs\apk\release\app-release.apk
    echo.
    echo To install on device:
    echo   adb install app\build\outputs\apk\release\app-release.apk
    echo.
) else (
    echo.
    echo BUILD FAILED!
    echo Check the error messages above.
    echo.
    echo Common issues:
    echo   - Keystore password incorrect in local.properties
    echo   - Android SDK not installed
    echo   - Missing dependencies
    echo.
)
goto end

:build_debug
echo.
echo Building Debug APK...
echo.
call gradlew.bat clean assembleDebug

if %ERRORLEVEL% EQU 0 (
    echo.
    echo ==========================================
    echo BUILD SUCCESSFUL!
    echo ==========================================
    echo.
    echo APK Location:
    echo   app\build\outputs\apk\debug\app-debug.apk
    echo.
    echo To install on device:
    echo   adb install app\build\outputs\apk\debug\app-debug.apk
    echo.
) else (
    echo.
    echo BUILD FAILED!
    echo.
)
goto end

:clean
echo.
echo Cleaning build...
call gradlew.bat clean
echo Clean complete!
goto end

:exit
echo Exiting...
exit /b 0

:end
pause
