#!/bin/bash
# testar.sh — testa a escolha da ISO na JVM (usa o org.json do Maven Central).
set -euo pipefail
A=$(cd "$(dirname "$0")" && pwd)
T=$(mktemp -d); trap 'rm -rf "$T"' EXIT
J="$A/build-teste/json-20231013.jar"
if [ ! -f "$J" ]; then
	mkdir -p "$(dirname "$J")"
	curl -fsSL -o "$J" https://repo1.maven.org/maven2/org/json/json/20231013/json-20231013.jar
fi
javac -nowarn -encoding UTF-8 -cp "$J" -d "$T" "$A/src/br/gsd/baixador/Escolha.java" "$A/teste/TesteEscolha.java"
java -Dfile.encoding=UTF-8 -Dstdout.encoding=UTF-8 -cp "$J:$T" TesteEscolha
