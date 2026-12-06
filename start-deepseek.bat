@echo off
chcp 65001 >nul 2>&1
setlocal
set "JDK=D:\Program Files\Java\jdk-21.0.12"
cd /d "%~dp0"

if "%DEEPSEEK_API_KEY%"=="" (
  echo [ERROR] DEEPSEEK_API_KEY is NOT set.
  echo.
  echo Option A (temporary, same CMD window):
  echo    set DEEPSEEK_API_KEY=sk-xxxxxxxx
  echo    start-deepseek.bat
  echo Option B (persistent):
  echo    setx DEEPSEEK_API_KEY sk-xxxxxxxx
  echo    then open a NEW terminal and run this script.
  pause
  exit /b 1
)
if not exist "%JDK%\bin\java.exe" (
  echo [ERROR] JDK 21 not found: %JDK%
  pause
  exit /b 1
)
if not exist "target\ops-agent-0.0.1-SNAPSHOT.jar" (
  echo [ERROR] Jar not found. Build first: mvn -s .mvn/settings.xml -B clean verify
  pause
  exit /b 1
)

echo ==================================================
echo  OpsAgent / DEEPSEEK profile
echo  Chat model : deepseek-flash  (remote)
echo  Embedding  : nomic-embed-text @ localhost:18134 (local)
echo  UI : http://localhost:8080/
echo  Keep this window open. Ctrl+C or close to stop.
echo ==================================================
echo [WARN] RAG corpus text will be sent to DeepSeek. Do not use sensitive data.
"%JDK%\bin\java.exe" -jar target\ops-agent-0.0.1-SNAPSHOT.jar --spring.profiles.active=deepseek
echo.
echo [INFO] Application exited.
pause
