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
for f in "$R"/sistema/usr/local/bin/* "$R"/sistema/usr/local/sbin/* "$R"/iso/*.sh "$GSD_LIB"/*.sh \
	"$R"/sistema/opt/gsd/gsd-* "$R"/sistema/opt/gsd/configurar "$R"/sistema/etc/init.d/gsd-*; do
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

# --- ajustes do Portage ---
gsd_portage_base "$T/pb" arm64
igual "pfl sem network-cron" "$(cat "$T/pb/etc/portage/package.use/gsd-base")" "app-portage/pfl -network-cron"
igual "sxhkd aceito sem keyword" "$(head -1 "$T/pb/etc/portage/package.accept_keywords/gsd-base")" "x11-misc/sxhkd **"
igual "placa falsa e xdotool em teste (~arch)" "$(tail -2 "$T/pb/etc/portage/package.accept_keywords/gsd-base" | tr '\n' ' ')" \
	"x11-misc/xdotool ~arm64 x11-drivers/xf86-video-dummy ~arm64 "
igual "/opt e serviços vão para o sistema instalado" \
	"$(for f in opt/gsd etc/init.d/gsd-placa etc/init.d/gsd-tela etc/init.d/gsd-vigia; do [[ " $GSD_ARQUIVOS " == *" $f "* ]] && echo -n ok; done)" "okokokok"
# placa falsa: decide sozinha e grava o xorg.conf.d do driver dummy
for f in "$R"/sistema/opt/gsd/gsd-placa "$R"/sistema/opt/gsd/gsd-vigia; do [ -x "$f" ] && ok "executável $(basename "$f")" || falha "não executável: $f"; done
grep -q 'Driver "dummy"' "$R/sistema/opt/gsd/gsd-placa" && ok "placa falsa usa o driver dummy" || falha "placa falsa sem driver dummy"
[ -s "$T/pb/etc/portage/package.license/gsd" ] && ok "licença do firmware" || falha "licença do firmware"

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


saida=$(FAKE_KIB=999,999,999 "$OD" gimp foto.png 2>&1); rc=$?
[[ "$saida" == *"ESTOU SEM ESPAÇO PARA COLOCAR O GENTOO (precisa"* ]] && [ ! -e "$B/gimp" ] &&
	ok "sem espaço abre a tela SEM ESPAÇO" || falha "sem espaço ($rc): $saida"

saida=$("$OD" gimp foto.png 2>/dev/null); rc=$?
igual "instala e abre o programa" "$saida" "gimp rodando: foto.png"
saida=$("$OD" gimp outra.png 2>/dev/null)
igual "segunda vez abre direto" "$saida" "gimp rodando: outra.png"

saida=$("$R/sistema/usr/local/bin/gsd-instalar" 2>&1); rc=$?
[ $rc = 0 ] && [ -z "$saida" ] && ok "instalador não abre fora do live" || falha "gsd-instalar fora do live ($rc): $saida"

# --- easter egg: Ctrl+8 # -> dev - desconhecido -> OMNIA -> volta ---
RZ="$T/raiz"; mkdir -p "$RZ"
export GSD_ESTADO="$RZ/var/lib/gsd"
LDM="$RZ/etc/lightdm/lightdm.conf.d/60-gsd-egg.conf"
cat >"$B/doas" <<EOF
#!/bin/bash
[ "\$1" = -n ] && shift
case "\$1" in
	/usr/local/sbin/gsd-emerge) shift; exec "$R/sistema/usr/local/sbin/gsd-emerge" "\$@" ;;
	/usr/local/sbin/gsd-egg-root) shift
		exec env DOAS_USER=fulano GSD_RAIZ="$RZ" GSD_REINICIAR="echo REINICIOU" "$R/sistema/usr/local/sbin/gsd-egg-root" "\$@" ;;
esac
exit 99
EOF
ATALHO="$R/sistema/usr/local/bin/gsd-atalho"

saida=$("$ATALHO" 2>&1)
[[ "$saida" == *"MODO DESENVOLVEDOR ATIVADO. PERA... VOCÊ NÃO É UM DEV! COMO VOCÊ TEM ACESSO A ISSO? ACHO MELHOR REMOVER."* ]] &&
	ok "1ª vez: mensagem do modo desenvolvedor" || falha "mensagem dev: $saida"
[[ "$saida" == *REINICIOU* ]] && grep -q '^autologin-user=dev$' "$LDM" && [ -e "$GSD_ESTADO/egg-ativo" ] &&
	[ "$(cat "$GSD_ESTADO/egg-usuario")" = fulano ] &&
	ok "reinicia no usuário dev" || falha "não preparou o usuário dev: $saida"

doas -n /usr/local/sbin/gsd-egg-root limpar
[ ! -e "$LDM" ] && ok "login automático vale uma vez só" || falha "não limpou o autologin"

# shellcheck disable=SC2016 # o $3 é do script falso
printf '#!/bin/bash\necho "${RESULTADO_FALSO:-perdeu}" >"$3"\n' >"$B/terminal-falso"
chmod +x "$B/terminal-falso"
saida=$(GSD_TERMINAL="$B/terminal-falso" "$R/sistema/usr/local/bin/gsd-jogo" 2>&1)
[[ "$saida" == *"VOCÊ MORREU SEM USAR O ATALHO ONEMO. VOCÊ NÃO É UM DEV."* ]] &&
	ok "perdeu: mensagem de morte" || falha "morte: $saida"
[[ "$saida" == *REINICIOU* ]] && grep -q '^autologin-user=fulano$' "$LDM" &&
	[ -e "$GSD_ESTADO/egg-desligado" ] && [ ! -e "$GSD_ESTADO/egg-ativo" ] &&
	ok "reinicia de volta no usuário normal e desliga o easter egg" || falha "não voltou: $saida"

saida=$(echo s | "$ATALHO" 2>&1)
[[ "$saida" == *"Quer jogar o jogo no seu usuário?"*"Tu é louco? Não posso fazer isso, senão seus dados são perdidos."* ]] &&
	ok "de novo + Sim" || falha "Sim: $saida"
saida=$(echo n | "$ATALHO" 2>&1)
[[ "$saida" == *"Nada acontece..."* && "$saida" != *REINICIOU* ]] && ok "de novo + Não" || falha "Não: $saida"

doas -n /usr/local/sbin/gsd-egg-root preparar >/dev/null 2>&1
[ $? = 4 ] && ok "desligado não reinicia mais" || falha "reiniciou com o easter egg desligado"
env DOAS_USER=root GSD_RAIZ="$T/raiz2" GSD_REINICIAR=true "$R/sistema/usr/local/sbin/gsd-egg-root" preparar 2>/dev/null
[ $? = 2 ] && ok "recusa usuário root como origem" || falha "aceitou root"
GSD_RAIZ="$T/raiz3" "$R/sistema/usr/local/sbin/gsd-egg-root" apagar-tudo 2>/dev/null
[ $? = 2 ] && ok "recusa ação desconhecida" || falha "aceitou ação desconhecida"

# --- gancho do bash ---
saida=$(GSD_SEM_GANCHO=1 bash -c ". '$R/sistema/etc/bash/bashrc.d/gsd.sh'; comandoquenaoexiste" 2>&1); rc=$?
[ $rc = 127 ] && [[ "$saida" == *"comando não encontrado"* ]] && ok "gancho do bash" || falha "gancho ($rc): $saida"

# --- jogo (Python) ---
for t in "$R"/tests/test_*.py; do
	if python3 -B "$t" >"$T/py.log" 2>&1; then ok "$(basename "$t")"; else falha "$(basename "$t")"; cat "$T/py.log"; fi
done

echo; [ $falhas = 0 ] && echo "TODOS OS TESTES PASSARAM" || { echo "$falhas FALHA(S)"; exit 1; }
