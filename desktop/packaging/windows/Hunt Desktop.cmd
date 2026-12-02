@echo off
setlocal enabledelayedexpansion
REM Launches Hunt Desktop as a standalone frameless Windows application window (no browser tabs/URL bar).
REM Requires JDK 17+ and Microsoft Edge (preinstalled on Windows 10/11).

set "SCRIPT_DIR=%~dp0"
set "DIST_BIN=%SCRIPT_DIR%..\..\build\install\hunt-desktop\bin\hunt-desktop.bat"
if not exist "%DIST_BIN%" (
  echo Error: Build first with gradlew.bat :desktop:installDist
  pause
  exit /b 1
)

set "LOG_FILE=%USERPROFILE%\.hunt-desktop\win-launch.log"
if not exist "%USERPROFILE%\.hunt-desktop" mkdir "%USERPROFILE%\.hunt-desktop"

REM Start the Hunt RF engine silently in the background on an ephemeral port
start /B "" cmd /c ""%DIST_BIN%" --headless --port 0 > "%LOG_FILE%" 2>&1"

set "APP_URL="
for /L %%i in (1,1,40) do (
  for /f "tokens=1,2" %%a in ('findstr /B "HUNT_DESKTOP_READY " "%LOG_FILE%" 2^>nul') do (
    set "APP_URL=%%b"
  )
  if defined APP_URL goto :open_app
  timeout /t 1 /nobreak >nul
)

echo Timed out waiting for Hunt Desktop engine. See %LOG_FILE%
pause
exit /b 1

:open_app
set "EDGE=%ProgramFiles(x86)%\Microsoft\Edge\Application\msedge.exe"
if not exist "%EDGE%" set "EDGE=%ProgramFiles%\Microsoft\Edge\Application\msedge.exe"
if exist "%EDGE%" (
  start "" "%EDGE%" --app=%APP_URL% --window-size=1380,860
) else (
  start "" "%APP_URL%"
)
