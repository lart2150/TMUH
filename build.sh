#!/bin/sh
# Builds tmg.jar (needs JDK 11+). Run: sh build.sh   then: java -jar tmg.jar
set -e
cd "$(dirname "$0")"
rm -rf out && mkdir -p out
javac --release 11 -d out src/tmg/*.java
printf 'Main-Class: tmg.Main\n' > out/MANIFEST.MF
jar cfm tmg.jar out/MANIFEST.MF -C out tmg
echo "built tmg.jar"
