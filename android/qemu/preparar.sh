#!/bin/bash
# preparar.sh [pasta] — junta o QEMU (Termux oficial, arm64) para ir dentro do APK.
# O QEMU é instalado com o apt do próprio Termux, na imagem Docker oficial termux/termux-docker
# (roda nativamente numa máquina arm64, ex.: ubuntu-24.04-arm do GitHub).
# Resultado: <pasta>/jniLibs/arm64-v8a/*.so e <pasta>/assets/qemu/ (firmware + keymaps)
set -euo pipefail
A=$(cd "$(dirname "$0")/.." && pwd)
OUT=$(realpath -m "${1:-$A/build-qemu}")
IMAGEM="${TERMUX_IMAGEM:-termux/termux-docker:aarch64}"
T=$(mktemp -d)
NOME="gsd-termux-$$"
trap 'docker rm -f "$NOME" >/dev/null 2>&1 || true; rm -rf "$T"' EXIT

[ "$(uname -m)" = aarch64 ] || echo "AVISO: máquina $(uname -m); a imagem $IMAGEM precisa de arm64 (ou qemu-user/binfmt)" >&2
docker pull -q "$IMAGEM"
docker run --name "$NOME" --security-opt seccomp=unconfined "$IMAGEM" bash -c '
	set -e
	# o espelho do Termux às vezes está no meio de uma sincronização: tenta de novo
	for i in 1 2 3 4 5; do
		apt-get update -q -o Acquire::Retries=3 2>&1 | tee "$PREFIX/tmp/apt.log"
		grep -q "^E:" "$PREFIX/tmp/apt.log" || break
		echo "apt update falhou (tentativa $i); esperando o espelho..." >&2
		[ "$i" = 5 ] && exit 1
		sleep $((i * 20))
	done
	apt-get install -y -q -o Acquire::Retries=3 qemu-system-aarch64-headless qemu-utils
	dpkg-query -W -f="\${Package} \${Version}\n" > "$PREFIX/tmp/versoes-gsd.txt"
	"$PREFIX/bin/qemu-system-aarch64" --version
'
docker cp "$NOME:/data/data/com.termux/files/usr" "$T/usr"
python3 "$A/qemu/preparar_qemu.py" "$T/usr" "$OUT" "$T/usr/tmp/versoes-gsd.txt"

du -sh "$OUT"/jniLibs "$OUT"/assets/*
