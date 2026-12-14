#!/bin/bash
# testar.sh — testa na JVM a escolha da ISO, o comando do QEMU e o cliente da nuvem
# (este último contra a API gsd-nuvem rodando em localhost com um Supabase falso, se houver Flask).
set -euo pipefail
A=$(cd "$(dirname "$0")" && pwd)
T=$(mktemp -d); trap 'rm -rf "$T"; [ -n "${SRV:-}" ] && kill "$SRV" 2>/dev/null || true' EXIT
J="$A/build-teste/json-20231013.jar"
if [ ! -f "$J" ]; then
	mkdir -p "$(dirname "$J")"
	c=org/json/json/20231013/json-20231013.jar
	for url in "https://maven-central.storage-download.googleapis.com/maven2/$c" \
		"https://repo1.maven.org/maven2/$c" "https://repo.maven.apache.org/maven2/$c"; do
		curl -fsSL --retry 6 --retry-delay 10 --retry-all-errors -o "$J" "$url" && break
	done
	[ -s "$J" ] || { echo "não consegui baixar o org.json" >&2; exit 1; }
fi
S="$A/src/br/gsd/baixador"
javac -nowarn -encoding UTF-8 -cp "$J" -d "$T" "$S/Escolha.java" "$S/Maquina.java" "$S/NuvemCliente.java" \
	"$S/GitHubCliente.java" "$S/Teclado.java" "$S/Png.java" "$S/Tela.java" "$S/Vigia.java" "$S/Estado.java" "$S/Serie.java" "$S/ClienteTela.java" \
	"$S/PonteTela.java" "$S/ServidorBytes.java" "$A/teste/TesteEscolha.java" "$A/teste/TesteMaquina.java" "$A/teste/TesteNuvem.java" \
	"$A/teste/br/gsd/baixador/TesteGitHub.java" "$A/teste/br/gsd/baixador/TesteTela.java"
JV=(java -Dfile.encoding=UTF-8 -Dstdout.encoding=UTF-8 -cp "$J:$T")
"${JV[@]}" TesteEscolha
"${JV[@]}" TesteMaquina
"${JV[@]}" br.gsd.baixador.TesteTela "$A/teste/qmp_falso.py"

# GitHub falso (device flow + Codespaces)
python3 "$A/teste/github_falso.py" 8766 >"$T/gh.log" 2>&1 &
GH=$!
for _ in $(seq 1 30); do curl -s -o /dev/null http://127.0.0.1:8766/user && break; sleep 0.3; done
"${JV[@]}" br.gsd.baixador.TesteGitHub http://127.0.0.1:8766 || { kill "$GH"; exit 1; }
kill "$GH"

PY="${PYTHON:-python3}"
if "$PY" -c 'import flask, requests' 2>/dev/null; then
	TOKEN=token-de-teste-1234567890
	(cd "$A/../nuvem" && exec "$PY" servidor_teste.py 8765 12 "$TOKEN") >"$T/srv.log" 2>&1 &
	SRV=$!
	for _ in $(seq 1 30); do curl -sf http://127.0.0.1:8765/saude >/dev/null && break; sleep 0.5; done
	"${JV[@]}" TesteNuvem http://127.0.0.1:8765 "$TOKEN"
else
	echo "(pulei o teste da nuvem: falta Flask — pip install -r nuvem/requirements.txt)"
fi
