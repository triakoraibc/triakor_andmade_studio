@rem
@rem Gradle startup script for Windows
@rem

@if "%DEBUG%" == "" @echo off
@setlocal

set DIRNAME=%~dp0
if "%DIRNAME%" == "" set DIRNAME=.
set APP_BASE_NAME=%~n0
set APP_HOME=%DIRNAME%

set DEFAULT_JVM_OPTS="-Xmx128m" "-XX:MaxMetaspaceSize=96m"

set JAVA_EXE=java.exe
"%JAVA_EXE%" %DEFAULT_JVM_OPTS% -classpath "%APP_HOME%\gradle\wrapper\gradle-wrapper.jar;%APP_HOME%\..\..\tools\gradle\gradle-8.11.1\lib\*;%APP_HOME%\..\..\tools\gradle\gradle-8.11.1\lib\plugins\*" org.gradle.wrapper.GradleWrapperMain %*

if errorlevel 1 exit /b 1
