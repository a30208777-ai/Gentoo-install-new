#!/bin/bash
# shellcheck disable=SC2015
# Testes do GSD que rodam em qualquer Linux (sem Gentoo, sem root): usam doas/emerge falsos.
set -u
R=$(cd "$(dirname "$0")/.." && pwd)
export GSD_LIB="$R/sistema/usr/local/lib/gsd" GSD_CONF="$R/sistema/etc/gsd/gsd.conf"
export GSD_CMDMAP="$R/sistema/etc/gsd/cmdmap"
T=$(mktemp -d); trap 'rm -rf "$T"' EXIT
falhas=0
ok() { echo "ok   - $1"; }
falha() { echo "FALHA - $1"; falhas=$((falhas + 1)); }
igual() { if [ "$2" = "$3" ]; then ok "$1"; else falha "$1: esperado [$3], veio [$2]"; fi; }

# shellcheck source=../sistema/usr/local/lib/gsd/comum.sh
. "$GSD_LIB/comum.sh"

# --- sintaxe ---
for f in "$R"/sistema/usr/local/bin/* "$R"/sistema/usr/local/sbin/* "$R"/iso/*.sh "$GSD_LIB"/*.sh; do
	bash -n "$f" && ok "sintaxe $(basename "$f")" || falha "sintaxe $f"
done

# --- latest-stage3 assinado ---
cat >"$T/latest.txt" <<'EOF'
-----BEGIN PGP SIGNED MESSAGE-----
Hash: SHA256

# Latest as of Mon, 30 Nov 2026 17:04:12 +0000
# ts=1796058252
20261130T170412Z/stage3-amd64-desktop-openrc-20261130T170412Z.tar.xz 412345678
-----BEGIN PGP SIGNATURE-----
iQIzBAEBCAAdFiEE
-----END PGP SIGNATURE-----
EOF
igual "parse do stage3 mais recente" "$(gsd_parse_latest <"$T/latest.txt")" \
	"20261130T170412Z/stage3-amd64-desktop-openrc-20261130T170412Z.tar.xz"

# --- tamanhos do emerge ---
igual "download em KiB" "$(echo 'Total: 3 packages (3 new, 3 binaries), Size of downloads: 98,532 KiB' | gsd_bytes_download)" "100896768"
igual "download em MiB" "$(echo 'Total: 1 package (1 new), Size of downloads: 2.5 MiB' | gsd_bytes_download)" "2621440"
igual "sem download" "$(echo 'Total: 0 packages' | gsd_bytes_download)" "0"
igual "humano" "$(gsd_humano 1610612736)" "1.5 GB"

# --- tela SEM ESPAÇO ---
igual "texto SEM ESPAÇO" "$(gsd_texto_sem_espaco '(livre 1 GB)')" "ESTOU SEM ESPAÇO PARA COLOCAR O GENTOO (livre 1 GB)"
saida=$(DISPLAY='' WAYLAND_DISPLAY='' gsd_sem_espaco "(x)" 2>&1)
[[ "$saida" == *"==== SEM ESPAÇO ===="* && "$saida" == *"ESTOU SEM ESPAÇO PARA COLOCAR O GENTOO (x)"* ]] &&
	ok "tela SEM ESPAÇO no terminal" || falha "tela SEM ESPAÇO: $saida"

# --- resolver comandos ---
igual "mapa firefox" "$(gsd_resolver firefox)" "www-client/firefox-bin firefox-bin"
igual "mapa gimp" "$(gsd_resolver gimp)" "media-gfx/gimp gimp"
mkdir -p "$T/repo/app-misc/cowsay2" "$T/repo/games-misc/fortune-mod"
igual "repo nome único" "$(PATH=/usr/bin:/bin GSD_REPO="$T/repo" gsd_resolver cowsay2)" "app-misc/cowsay2 cowsay2"
PATH=/usr/bin:/bin GSD_REPO="$T/repo" gsd_resolver naoexiste >/dev/null && falha "resolver inexistente" || ok "resolver inexistente"
gsd_atomo_valido "www-client/firefox-bin" && ok "átomo válido" || falha "átomo válido"
gsd_atomo_valido "x; rm -rf /" && falha "átomo malicioso aceito" || ok "átomo malicioso recusado"

# --- fluxo sob demanda com doas/emerge falsos ---
B="$T/bin"; mkdir -p "$B"; export HOME="$T/home" XDG_STATE_HOME="$T/home/.state"
cat >"$B/doas" <<EOF
#!/bin/bash
[ "\$1" = -n ] && shift
[ "\$1" = /usr/local/sbin/gsd-emerge ] || exit 99
shift
exec "$R/sistema/usr/local/sbin/gsd-emerge" "\$@"
EOF
cat >"$B/emerge" <<EOF
#!/bin/bash
if [[ " \$* " == *" --pretend "* ]]; then echo "Total: 1 package (1 binary), Size of downloads: \${FAKE_KIB:-1,000} KiB"; exit 0; fi
printf '#!/bin/sh\necho "gimp rodando: \$*"\n' >"$B/gimp"; chmod +x "$B/gimp"; exit 0
EOF
chmod +x "$B/doas" "$B/emerge"
OD="$R/sistema/usr/local/bin/gsd-ondemand"
export PATH="$B:/usr/bin:/bin" DISPLAY='' WAYLAND_DISPLAY=''

saida=$("$OD" gimp foto.png 2>&1); rc=$?
[ $rc = 127 ] && [[ "$saida" == *"Ctrl+8 e depois #"* ]] && ok "sem permissão: pede Ctrl+8 #" || falha "sem permissão ($rc): $saida"

GSD_LIB="$GSD_LIB" "$R/sistema/usr/local/bin/gsd-atalho" 2>/dev/null
[ -e "$XDG_STATE_HOME/gsd/permitido" ] && ok "Ctrl+8 # permite" || falha "Ctrl+8 # não permitiu"

saida=$(FAKE_KIB=999,999,999 "$OD" gimp foto.png 2>&1); rc=$?
[[ "$saida" == *"ESTOU SEM ESPAÇO PARA COLOCAR O GENTOO (precisa"* ]] && [ ! -e "$B/gimp" ] &&
	ok "sem espaço abre a tela SEM ESPAÇO" || falha "sem espaço ($rc): $saida"

saida=$("$OD" gimp foto.png 2>/dev/null); rc=$?
igual "instala e abre o programa" "$saida" "gimp rodando: foto.png"
saida=$("$OD" gimp outra.png 2>/dev/null)
igual "segunda vez abre direto" "$saida" "gimp rodando: outra.png"

GSD_LIB="$GSD_LIB" "$R/sistema/usr/local/bin/gsd-atalho" 2>/dev/null
[ ! -e "$XDG_STATE_HOME/gsd/permitido" ] && ok "Ctrl+8 # de novo desliga" || falha "não desligou"

# --- gancho do bash ---
saida=$(GSD_SEM_GANCHO=1 bash -c ". '$R/sistema/etc/bash/bashrc.d/gsd.sh'; comandoquenaoexiste" 2>&1); rc=$?
[ $rc = 127 ] && [[ "$saida" == *"comando não encontrado"* ]] && ok "gancho do bash" || falha "gancho ($rc): $saida"

echo; [ $falhas = 0 ] && echo "TODOS OS TESTES PASSARAM" || { echo "$falhas FALHA(S)"; exit 1; }
