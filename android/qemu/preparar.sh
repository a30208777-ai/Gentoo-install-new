#!/bin/bash
# preparar.sh [pasta] — junta o QEMU (Termux, arm64) e o noVNC para ir dentro do APK.
# Resultado: <pasta>/jniLibs/arm64-v8a/*.so e <pasta>/assets/{qemu,novnc}/
set -euo pipefail
A=$(cd "$(dirname "$0")/.." && pwd)
OUT=$(realpath -m "${1:-$A/build-qemu}")
NOVNC_VERSAO="${NOVNC_VERSAO:-1.5.0}"
python3 "$A/qemu/preparar_qemu.py" "$OUT"
T=$(mktemp -d); trap 'rm -rf "$T"' EXIT
curl -fsSL --retry 5 -o "$T/novnc.tar.gz" "https://github.com/novnc/noVNC/archive/refs/tags/v$NOVNC_VERSAO.tar.gz"
tar -xzf "$T/novnc.tar.gz" -C "$T"
N="$OUT/assets/novnc"
rm -rf "$N"; mkdir -p "$N"
cp -r "$T/noVNC-$NOVNC_VERSAO/"{app,core,vendor,vnc.html,LICENSE.txt} "$N/"
echo "noVNC $NOVNC_VERSAO (MPL-2.0): https://github.com/novnc/noVNC" > "$N/VERSAO.txt"
du -sh "$OUT"/jniLibs "$OUT"/assets/*
