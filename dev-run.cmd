@echo off
rem ============================================================
rem  ai-daily-digest dev runner (Windows)
rem  Uses local JDK 21 (C:\Users\19284\jdk-21) without changing
rem  the system-wide JAVA_HOME. Git Bash `mvn` is broken on this
rem  machine, so we always call mvn.cmd.
rem  Usage: double-click or run from any terminal:
rem      dev-run.cmd
rem ============================================================
set "JAVA_HOME=C:\Users\19284\jdk-21"
rem 65001 = UTF-8 代码页，否则中文日志在黑窗口里是乱码
chcp 65001 >nul
echo [dev-run] JAVA_HOME=%JAVA_HOME%
"%JAVA_HOME%\bin\java.exe" -version
echo.
echo Starting Spring Boot ... press Ctrl+C to stop
echo 日志同时写入: logs\ai-daily-digest.log
call "D:\apache-maven-3.9.10-bin\apache-maven-3.9.10\bin\mvn.cmd" spring-boot:run
