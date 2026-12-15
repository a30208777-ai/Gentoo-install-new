# shellcheck shell=bash
# Funções do Linux mod (GSD). Os scripts do Gentoo (comum.sh) também valem aqui.
GSD_CONF=/linux-mod/lib/gsd.conf
GSD_LIB=/linux-mod/lib
export GSD_CONF GSD_LIB
# shellcheck source=/dev/null
. /linux-mod/lib/comum.sh
DADOS=/linux-mod/dados          # o disco de dados (ou uma pasta na memória, se não tiver disco)
GENTOO=/GENTOO                  # o Gentoo sob demanda
SISTEMA_CONF="$DADOS/config/sistema.conf"
TITULO="Linux mod do GSD"

na_maquina_virtual() {
	grep -qs QEMU /sys/class/dmi/id/sys_vendor /sys/class/dmi/id/product_name \
		|| grep -qs 'linux,dummy-virt\|qemu' /proc/device-tree/compatible
}
gentoo_pronto() { [ -e "$GENTOO/etc/gentoo-release" ] && [ -e "$GENTOO/.gsd-pronto" ]; }

# roda o próprio script como root (doas sem senha no live), levando a tela junto
como_root() {
	[ "$(id -u)" = 0 ] && return 0
	exec doas -n env DISPLAY="${DISPLAY:-}" XAUTHORITY="${XAUTHORITY:-$HOME/.Xauthority}" \
		LANG="${LANG:-pt_BR.UTF-8}" GSD_USUARIO="$(id -un)" "$0" "$@"
}
