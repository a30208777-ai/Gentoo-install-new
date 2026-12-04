#!/bin/bash
# preparar.sh [pasta] — junta o QEMU (Termux oficial, arm64) e o noVNC para ir dentro do APK.
# O QEMU é instalado com o apt do próprio Termux, na imagem Docker oficial termux/termux-docker
# (roda nativamente numa máquina arm64, ex.: ubuntu-24.04-arm do GitHub).
# Resultado: <pasta>/jniLibs/arm64-v8a/*.so e <pasta>/assets/{qemu,novnc}/
set -euo pipefail
A=$(cd "$(dirname "$0")/.." && pwd)
OUT=$(realpath -m "${1:-$A/build-qemu}")
IMAGEM="${TERMUX_IMAGEM:-termux/termux-docker:aarch64}"
NOVNC_VERSAO="${NOVNC_VERSAO:-1.5.0}"
T=$(mktemp -d)
NOME="gsd-termux-$$"
trap 'docker rm -f "$NOME" >/dev/null 2>&1 || true; rm -rf "$T"' EXIT

[ "$(uname -m)" = aarch64 ] || echo "AVISO: máquina $(uname -m); a imagem $IMAGEM precisa de arm64 (ou qemu-user/binfmt)" >&2
docker pull -q "$IMAGEM"
docker run --name "$NOME" --security-opt seccomp=unconfined "$IMAGEM" bash -c '
	set -e
	apt-get update -q
	apt-get install -y -q qemu-system-aarch64-headless qemu-utils
	dpkg-query -W -f="\${Package} \${Version}\n" > "$PREFIX/tmp/versoes-gsd.txt"
	"$PREFIX/bin/qemu-system-aarch64" --version
'
docker cp "$NOME:/data/data/com.termux/files/usr" "$T/usr"
python3 "$A/qemu/preparar_qemu.py" "$T/usr" "$OUT" "$T/usr/tmp/versoes-gsd.txt"

curl -fsSL --retry 5 -o "$T/novnc.tar.gz" "https://github.com/novnc/noVNC/archive/refs/tags/v$NOVNC_VERSAO.tar.gz"
tar -xzf "$T/novnc.tar.gz" -C "$T"
N="$OUT/assets/novnc"
rm -rf "$N"; mkdir -p "$N"
cp -r "$T/noVNC-$NOVNC_VERSAO/"{app,core,vendor,vnc.html,LICENSE.txt} "$N/"
echo "noVNC $NOVNC_VERSAO (MPL-2.0): https://github.com/novnc/noVNC" > "$N/VERSAO.txt"
du -sh "$OUT"/jniLibs "$OUT"/assets/*
