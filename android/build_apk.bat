@echo off
chcp 65001 >nul
cd /d "%~dp0"

if not defined ANDROID_HOME (
    echo [Hint] Please set ANDROID_HOME to your Android SDK directory.
)
if not defined JAVA_HOME (
    echo [Hint] Please set JAVA_HOME to your JDK 17+ directory.
)

echo Building StudyTracker Debug APK...
if exist gradlew.bat (
    call gradlew.bat assembleDebug
) else (
    call gradle assembleDebug
)

if %errorlevel% neq 0 (
    echo Build failed!
    pause
    exit /b %errorlevel%
)

echo.
echo Build succeeded! APK output:
echo %~dp0app\build\outputs\apk\debug\app-debug.apk
pause
