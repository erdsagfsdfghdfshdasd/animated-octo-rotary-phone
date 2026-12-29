@echo off
cd /d "%~dp0"
call gradlew.bat build
if errorlevel 1 (
  echo Build failed. Copy the error above and send it to Claude.
) else (
  echo Done. Use blockphone-1.0.0.jar
  explorer build\libs
)
pause
