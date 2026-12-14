# shellcheck shell=bash
# Funções comuns do GSD (Gentoo Sob Demanda).

GSD_CONF="${GSD_CONF:-/etc/gsd/gsd.conf}"
# shellcheck source=/dev/null
[ -r "$GSD_CONF" ] && . "$GSD_CONF"

: "${GSD_MIRROR:=https://distfiles.gentoo.org}"
# GTK4 por software: sem isso o zenity abre em branco em máquina virtual sem 3D
export GSK_RENDERER="${GSK_RENDERER:-cairo}"
# largura das janelas de mensagem: o texto quebra em linhas em vez de sair da tela
: "${GSD_LARGURA:=460}"
# sem idioma UTF-8 o zenity recusa textos com acento ("VOCÊ", "Não") e não abre nada
case "${LC_ALL:-${LC_CTYPE:-${LANG:-}}}" in
	*UTF-8* | *utf8* | *UTF8* | *utf-8*) ;;
	*) export LC_ALL=C.UTF-8 ;;
esac
: "${GSD_STAGE3_FLAVOR:=desktop-openrc}"
: "${GSD_MIN_DISCO_GB:=20}"
: "${GSD_FATOR_ESPACO:=4}"
: "${GSD_MARGEM_MB:=512}"
: "${GSD_SEM_ESPACO_TITULO:=SEM ESPAÇO}"
: "${GSD_SEM_ESPACO_TEXTO:=ESTOU SEM ESPAÇO PARA COLOCAR O GENTOO {e}}"
: "${GSD_ESTADO:=/var/lib/gsd}"
: "${GSD_EGG_TITULO:=Modo desenvolvedor}"
: "${GSD_EGG_MSG:=MODO DESENVOLVEDOR ATIVADO. PERA... VOCÊ NÃO É UM DEV! COMO VOCÊ TEM ACESSO A ISSO? ACHO MELHOR REMOVER.}"
: "${GSD_EGG_MORTE_TITULO:=VOCÊ MORREU}"
: "${GSD_EGG_MORTE:=VOCÊ MORREU SEM USAR O ATALHO ONEMO. VOCÊ NÃO É UM DEV.}"
: "${GSD_EGG_VITORIA:=Você derrotou a OMNIA e salvou o mundo. Voltando ao seu usuário...}"
: "${GSD_EGG_PERGUNTA:=Quer jogar o jogo no seu usuário?}"
: "${GSD_EGG_SIM:=Tu é louco? Não posso fazer isso, senão seus dados são perdidos.}"
: "${GSD_EGG_NAO:=Nada acontece...}"
: "${GSD_CMDMAP:=/etc/gsd/cmdmap}"
: "${GSD_REPO:=/var/db/repos/gentoo}"

# Arquivos do GSD copiados do live para o Gentoo instalado
# shellcheck disable=SC2034 # usado pelo gsd-instalar-base
GSD_ARQUIVOS="etc/gsd/gsd.conf etc/gsd/sxhkdrc etc/gsd/cmdmap etc/bash/bashrc.d/gsd.sh \
etc/xdg/autostart/gsd-atalho.desktop etc/env.d/99gsd etc/xdg/xfce4/helpers.rc etc/xdg/mimeapps.list \
usr/local/share/xfce4 usr/local/lib/gsd usr/local/bin/gsd-ondemand \
usr/local/bin/gsd-atalho usr/local/bin/gsd-executar usr/local/sbin/gsd-emerge \
usr/local/share/applications usr/local/bin/gsd-jogo usr/local/bin/gsd-egg-sessao \
usr/local/sbin/gsd-egg-root etc/xdg/autostart/gsd-egg.desktop \
opt/gsd etc/init.d/gsd-placa etc/init.d/gsd-tela etc/init.d/gsd-vigia"

gsd_log() { printf '[gsd] %s\n' "$*" >&2; }
gsd_morrer() { gsd_log "ERRO: $*"; exit 1; }

gsd_tem_gui() {
	[ -n "${DISPLAY:-}${WAYLAND_DISPLAY:-}" ] && command -v zenity >/dev/null 2>&1
}

gsd_avisar() { # título texto
	if gsd_tem_gui; then
		zenity --info --width="$GSD_LARGURA" --title="$1" --text="$2" 2>/dev/null
	else
		printf '%s: %s\n' "$1" "$2" >&2
	fi
}

gsd_alertar() { # título texto (aviso forte, com botão OK)
	if gsd_tem_gui; then
		zenity --warning --width="$GSD_LARGURA" --title="$1" --text="$2" --ok-label=OK 2>/dev/null
	else
		printf '\n==== %s ====\n%s\n\n' "$1" "$2" >&2
	fi
}

gsd_perguntar_sn() { # título pergunta -> 0 = Sim
	if gsd_tem_gui; then
		zenity --question --width="$GSD_LARGURA" --title="$1" --text="$2" --ok-label=Sim --cancel-label=Não 2>/dev/null
	else
		local r
		printf '%s [s/n] ' "$2" >&2
		read -r r
		[[ "$r" =~ ^[sS] ]]
	fi
}

# Uma janela por programa: se NOME já está aberto, traz a janela dele (título TITULO) para a
# frente e sai, em vez de abrir outra igual. A trava dura enquanto o processo viver (fd 9).
gsd_uma_vez() { # nome título
	local trava
	trava="${TMPDIR:-/tmp}/gsd-$(id -u)-$1.trava"
	exec 9>>"$trava"
	if ! flock -n 9; then
		if [ -n "${DISPLAY:-}" ] && command -v wmctrl >/dev/null 2>&1; then
			wmctrl -a "$2" 2>/dev/null
		fi
		exit 0
	fi
}

gsd_notificar() { # texto
	if [ -n "${DISPLAY:-}${WAYLAND_DISPLAY:-}" ] && command -v notify-send >/dev/null 2>&1; then
		notify-send -a "Gentoo Sob Demanda" "Gentoo Sob Demanda" "$1"
	else
		printf '[gsd] %s\n' "$1" >&2
	fi
}

# Monta o texto da tela SEM ESPAÇO trocando {e} pelo detalhe
gsd_texto_sem_espaco() {
	local t="$GSD_SEM_ESPACO_TEXTO"
	printf '%s\n' "${t//\{e\}/$1}"
}

# Abre a tela "SEM ESPAÇO"
gsd_sem_espaco() { # detalhe
	local texto
	texto=$(gsd_texto_sem_espaco "$1")
	if gsd_tem_gui; then
		zenity --error --width="$GSD_LARGURA" --title="$GSD_SEM_ESPACO_TITULO" --text="$texto" 2>/dev/null
	else
		printf '\n==== %s ====\n%s\n\n' "$GSD_SEM_ESPACO_TITULO" "$texto" >&2
	fi
}

gsd_arch() {
	case "$(uname -m)" in
		x86_64) echo amd64 ;;
		aarch64 | arm64) echo arm64 ;;
		*) return 1 ;;
	esac
}

# Caminho do binhost oficial por arquitetura
gsd_binhost() { # arch
	case "$1" in
		amd64) echo "$GSD_MIRROR/releases/amd64/binpackages/23.0/x86-64" ;;
		arm64) echo "$GSD_MIRROR/releases/arm64/binpackages/23.0/arm64" ;;
		*) return 1 ;;
	esac
}

# Lê o latest-stage3-*.txt (assinado) e devolve o caminho relativo do tarball
gsd_parse_latest() {
	awk '/^-----BEGIN PGP SIGNATURE/ { exit }
	     /^#/ || /^-----/ || /^Hash:/ || NF == 0 { next }
	     $1 ~ /stage3-.*\.tar\.(xz|bz2)$/ { print $1; exit }'
}

# URL do stage3 mais recente
gsd_url_stage3() { # arch
	local base txt rel
	base="$GSD_MIRROR/releases/$1/autobuilds"
	txt=$(wget -qO- "$base/latest-stage3-$1-$GSD_STAGE3_FLAVOR.txt") || return 1
	rel=$(printf '%s\n' "$txt" | gsd_parse_latest)
	[ -n "$rel" ] || return 1
	echo "$base/$rel"
}

# Bytes livres no sistema de arquivos de um caminho
gsd_livre_bytes() { df -PB1 "$1" | awk 'NR == 2 { print $4 }'; }

gsd_humano() { # bytes -> "1.5 GB"
	awk -v b="$1" 'BEGIN { split("B KB MB GB TB", u); i = 1
		while (b >= 1024 && i < 5) { b /= 1024; i++ }
		printf (i == 1 ? "%d %s" : "%.1f %s"), b, u[i] }'
}

# Extrai o "Size of downloads" da saída do emerge --pretend, em bytes
gsd_bytes_download() {
	awk '/Size of downloads:/ {
		s = $0; sub(/.*Size of downloads: */, "", s)
		split(s, p, " "); n = p[1]; gsub(/,/, "", n)
		m = 1; if (p[2] ~ /^KiB/) m = 1024; else if (p[2] ~ /^MiB/) m = 1048576
		else if (p[2] ~ /^GiB/) m = 1073741824
		printf "%d\n", n * m; f = 1 }
		END { if (!f) print 0 }'
}

# Resolve um comando para "átomo comando_real". Ordem:
#   1. mapa local (/etc/gsd/cmdmap)  2. e-file (pfl)  3. pacote com o mesmo nome no repositório
gsd_resolver() { # comando
	local cmd="$1" linha atomo cands
	if [ -r "$GSD_CMDMAP" ]; then
		linha=$(awk -v c="$cmd" '$1 == c && $1 !~ /^#/ { print $2, ($3 ? $3 : $1); exit }' "$GSD_CMDMAP")
		[ -n "$linha" ] && { echo "$linha"; return 0; }
	fi
	if command -v e-file >/dev/null 2>&1; then
		atomo=$(e-file "/usr/bin/$cmd" 2>/dev/null | awk '/^ *\*/ { print $2; exit }')
		[ -z "$atomo" ] && atomo=$(e-file "$cmd" 2>/dev/null | awk '/^ *\*/ { print $2; exit }')
		[ -n "$atomo" ] && { echo "$atomo $cmd"; return 0; }
	fi
	if [ -d "$GSD_REPO" ]; then
		cands=$(cd "$GSD_REPO" && for d in */"$cmd"; do [ -d "$d" ] && echo "$d"; done)
		if [ "$(printf '%s\n' "$cands" | grep -c .)" = 1 ]; then
			echo "$cands $cmd"
			return 0
		fi
	fi
	return 1
}

# Ajustes do Portage para os pacotes da base (usado pelo instalador e pela ISO)
gsd_portage_base() { # raiz arch
	local p="$1/etc/portage"
	mkdir -p "$p/package.use" "$p/package.accept_keywords" "$p/package.license"
	# pfl: sem o cron de rede (ele exigiria util-linux[caps])
	echo "app-portage/pfl -network-cron" >"$p/package.use/gsd-base"
	# sxhkd (atalhos) não tem keyword em todas as arquiteturas (ex.: arm64): aceita qualquer uma
	echo "x11-misc/sxhkd **" >"$p/package.accept_keywords/gsd-base"
	# /opt/gsd: xdotool e a placa falsa podem estar só em teste (~arch) em algumas arquiteturas
	printf '%s\n' "x11-misc/xdotool ~$2" "x11-drivers/xf86-video-dummy ~$2" >>"$p/package.accept_keywords/gsd-base"
	echo "sys-kernel/linux-firmware linux-fw-redistributable" >"$p/package.license/gsd"
}

gsd_atomo_valido() { [[ "$1" =~ ^[a-z0-9+_-]+/[A-Za-z0-9+_.-]+$ ]]; }

gsd_e_live() { [ -e /etc/gsd/live ]; }
