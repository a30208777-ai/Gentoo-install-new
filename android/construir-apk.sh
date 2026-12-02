#!/bin/bash
# construir-apk.sh [pasta_saida] — monta o APK do Baixador GSD só com o SDK do Android
# (aapt2 + d8 + zipalign + apksigner), sem Gradle. Precisa de ANDROID_HOME e JDK 17+.
set -euo pipefail
A=$(cd "$(dirname "$0")" && pwd)
OUT=$(realpath -m "${1:-$A/build}")
SDK="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}"
[ -d "$SDK" ] || { echo "defina ANDROID_HOME (SDK do Android)" >&2; exit 1; }
BT=$(find "$SDK/build-tools" -mindepth 1 -maxdepth 1 -type d | sort -V | tail -1)
# plataforma estável mais nova (android-NN, sem prévias como android-37.2); senão, qualquer uma
JAR=$(find "$SDK/platforms" -mindepth 2 -maxdepth 2 -name android.jar -path '*/android-[0-9][0-9]/*' | sort -V | tail -1)
[ -n "$JAR" ] || JAR=$(find "$SDK/platforms" -mindepth 2 -maxdepth 2 -name android.jar | sort -V | tail -1)
# o android.jar não tem java.lang.invoke.LambdaMetafactory (lambdas): o SDK traz os stubs à parte
LAMBDA="$BT/core-lambda-stubs.jar"
[ -f "$LAMBDA" ] || { echo "faltou $LAMBDA" >&2; exit 1; }
echo "build-tools: $BT"
echo "plataforma:  $JAR"
VCODE="${GSD_VERSAO_CODIGO:-1}"
VNOME="${GSD_VERSAO_NOME:-1.0}"

rm -rf "$OUT"
mkdir -p "$OUT/classes" "$OUT/dex"
mapfile -t fontes < <(find "$A/src" -name '*.java')
javac -nowarn -encoding UTF-8 -source 8 -target 8 -bootclasspath "$JAR:$LAMBDA" -classpath "$JAR" \
	-d "$OUT/classes" "${fontes[@]}"
mapfile -t classes < <(find "$OUT/classes" -name '*.class')
"$BT/d8" --release --min-api 24 --lib "$JAR" --output "$OUT/dex" "${classes[@]}"
"$BT/aapt2" link -o "$OUT/base.apk" --manifest "$A/AndroidManifest.xml" -I "$JAR" \
	--version-code "$VCODE" --version-name "$VNOME"
(cd "$OUT/dex" && zip -q -X "$OUT/base.apk" classes.dex)
"$BT/zipalign" -f -p 4 "$OUT/base.apk" "$OUT/alinhado.apk"

KS="${GSD_KEYSTORE:-$OUT/chave.jks}"
if [ ! -f "$KS" ]; then
	keytool -genkeypair -keystore "$KS" -storepass android -keypass android -alias gsd \
		-keyalg RSA -keysize 2048 -validity 10000 -dname "CN=Gentoo Sob Demanda" >/dev/null
fi
"$BT/apksigner" sign --ks "$KS" --ks-pass pass:android --key-pass pass:android --ks-key-alias gsd \
	--out "$OUT/gsd-baixador.apk" "$OUT/alinhado.apk"
"$BT/apksigner" verify --print-certs "$OUT/gsd-baixador.apk" | head -3
"$BT/aapt2" dump badging "$OUT/gsd-baixador.apk" | head -4
ls -lh "$OUT/gsd-baixador.apk"
