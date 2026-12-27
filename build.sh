#!/bin/sh
# Builds tmuh.jar (needs JDK 11+). Run: sh build.sh   then: java -jar tmuh.jar
set -e
cd "$(dirname "$0")"
rm -rf out && mkdir -p out
javac --release 11 -d out src/tmuh/*.java
printf 'Main-Class: tmuh.Main\n' > out/MANIFEST.MF
jar cfm tmuh.jar out/MANIFEST.MF -C out tmuh
echo "built tmuh.jar"
