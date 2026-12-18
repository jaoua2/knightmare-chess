@echo off
cd /d "%~dp0"
if not exist build mkdir build
javac -encoding UTF-8 -d build Engine.java KnightmareServer.java
if errorlevel 1 (
  echo.
  echo Could not compile. You need a Java JDK, version 11 or newer: https://adoptium.net
  pause
  exit /b 1
)
java -cp build KnightmareServer %*
pause
