@echo off
rem ============================================================
rem  ai-daily-digest dev runner (Windows)
rem  Uses a local JDK 21 without changing
rem  the system-wide JAVA_HOME. Git Bash `mvn` is broken on this
rem  machine, so we always call mvn.cmd.
rem  Usage: double-click or run from any terminal:
rem      dev-run.cmd
rem
rem  G18：数据库口令不再写进任何文件。首次使用请先设一次（用户级，永久生效）：
rem      setx MYSQL_PWD 你的密码
rem  然后**新开一个终端**再运行本脚本。
rem ============================================================
rem 默认取 C:\Users\<当前用户>\jdk-21；你的 JDK 装在别处就先设一次：
rem     setx DEV_JDK_HOME D:\jdk-21
if "%DEV_JDK_HOME%"=="" set "DEV_JDK_HOME=C:\Users\%USERNAME%\jdk-21"
set "JAVA_HOME=%DEV_JDK_HOME%"
if "%MYSQL_PWD%"=="" (
  echo [dev-run] WARNING: MYSQL_PWD is not set - the app will fail to connect to MySQL.
  echo [dev-run] Run once:  setx MYSQL_PWD your_password   then reopen the terminal.
)
rem AD-51：LLM 的 key 同样只从环境变量读（写进任何文件 = 进 git = 泄露）。
rem 没设不会启动失败，只是每次调 LLM 都 401 → 走降级（日报照出，没有机器摘要）。
if "%LLM_API_KEY%"=="" (
  echo [dev-run] WARNING: LLM_API_KEY is not set - real LLM calls will FAIL and fall back.
  echo [dev-run] Run once:  setx LLM_API_KEY your_deepseek_key   then reopen the terminal.
  echo [dev-run] To use the free Mock engine instead: set LLM_ENABLED=false
)
rem 65001 = UTF-8 代码页，否则中文日志在黑窗口里是乱码
chcp 65001 >nul
echo [dev-run] JAVA_HOME=%JAVA_HOME%
"%JAVA_HOME%\bin\java.exe" -version
echo.
echo Starting Spring Boot ... press Ctrl+C to stop
echo 日志同时写入: logs\ai-daily-digest.log
call "D:\apache-maven-3.9.10-bin\apache-maven-3.9.10\bin\mvn.cmd" spring-boot:run
