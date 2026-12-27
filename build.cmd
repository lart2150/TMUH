@echo off
rem Builds tmuh.jar (needs JDK 11+). Then run: java -jar tmuh.jar
cd /d "%~dp0"
if exist out rmdir /s /q out
mkdir out
javac --release 11 -d out src\tmuh\*.java || exit /b 1
echo Main-Class: tmuh.Main> out\MANIFEST.MF
jar cfm tmuh.jar out\MANIFEST.MF -C out tmuh || exit /b 1
echo built tmuh.jar
