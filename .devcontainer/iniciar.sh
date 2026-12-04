#!/bin/bash
# Roda toda vez que o Codespace liga (postStartCommand): atualiza tudo e liga a ISO.
# O start.py fica em segundo plano; a tela fica na porta 8090 (privada, só o dono acessa).
cd "$(dirname "$0")/.." || exit 1
mkdir -p "$HOME/gsd"
LOG="$HOME/gsd/iniciar.log"
{
	echo "== $(date -u '+%F %T') =="
	git pull --ff-only || echo "(git pull não deu; seguindo com o código que já está aqui)"
	pkill -f 'start.py' 2>/dev/null
	pkill -f 'qemu-system' 2>/dev/null
	sleep 1
} >>"$LOG" 2>&1
# --atualizar: baixa a ISO só se a release tiver uma mais nova (a primeira vez demora: 2,8 GB)
nohup setsid python3 start.py --atualizar "$HOME/gsd" --disco "$HOME/gsd/disco.qcow2" \
	--porta 8090 --nao-abrir >>"$LOG" 2>&1 </dev/null &
echo "start.py iniciado (log em $LOG)"
