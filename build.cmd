@echo off
rem Builds tmg.jar (needs JDK 11+). Then run: java -jar tmg.jar
cd /d "%~dp0"
if exist out rmdir /s /q out
mkdir out
javac --release 11 -d out src\tmg\*.java || exit /b 1
echo Main-Class: tmg.Main> out\MANIFEST.MF
jar cfm tmg.jar out\MANIFEST.MF -C out tmg || exit /b 1
echo built tmg.jar
