@echo off
chcp 65001 >nul 2>&1
setlocal
set "JDK=D:\Program Files\Java\jdk-21.0.12"
cd /d "%~dp0"

if not exist "%JDK%\bin\java.exe" (
  echo [ERROR] JDK 21 not found: %JDK%
  echo Edit the JDK variable at the top of this script.
  pause
  exit /b 1
)
if not exist "target\ops-agent-0.0.1-SNAPSHOT.jar" (
  echo [ERROR] Jar not found. Build the project first:
  echo   mvn -s .mvn/settings.xml -B clean verify
  pause
  exit /b 1
)

echo ==================================================
echo  OpsAgent / LOCAL profile (Ollama qwen2.5:7b)
echo  UI : http://localhost:8080/
echo  API: http://localhost:8080/api/agent/chat
echo  Keep this window open. Ctrl+C or close to stop.
echo ==================================================
"%JDK%\bin\java.exe" -jar target\ops-agent-0.0.1-SNAPSHOT.jar
echo.
echo [INFO] Application exited.
pause
