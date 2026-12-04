# shellcheck shell=bash
# GSD: quando um comando não existe no terminal, o Gentoo instala na hora.
command_not_found_handle() {
	if [ -x /usr/local/bin/gsd-ondemand ] && [ -z "${GSD_SEM_GANCHO:-}" ]; then
		/usr/local/bin/gsd-ondemand "$@"
		return $?
	fi
	printf 'bash: %s: comando não encontrado\n' "$1" >&2
	return 127
}
