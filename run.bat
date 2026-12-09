@echo off
cd /d %~dp0
if exist .env for /f "usebackq tokens=1,* delims==" %%a in (".env") do set "%%a=%%b"
if not exist target\quote-parser-1.0.0.jar call mvn -q -DskipTests package
java -jar target\quote-parser-1.0.0.jar
