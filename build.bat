@echo off
setlocal
rem JDK21 is scoped to this process only. No system/user env var is changed.
set "JDK=D:\Program Files\Java\jdk-21.0.12"
cd /d "%~dp0"

if not exist "%JDK%\bin\java.exe" (
  echo [ERROR] JDK 21 not found: %JDK%
  echo Edit the JDK variable at the top of this script.
  exit /b 1
)

set "JAVA_HOME=%JDK%"
set "PATH=%JDK%\bin;%PATH%"
echo [INFO] JAVA_HOME(process-local) = %JAVA_HOME%
echo [INFO] Running: mvn -s .mvn/settings.xml %*

mvn -s .mvn/settings.xml %*
set "RC=%ERRORLEVEL%"
endlocal & exit /b %RC%
