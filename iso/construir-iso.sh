#!/bin/bash
# construir-iso.sh — gera a ISO "Gentoo Sob Demanda" (live XFCE leve) a partir do stage3 mais recente.
# Uso (como root, em qualquer Linux x86_64 ou arm64 com internet, ~16 GB livres):
#   sudo ./iso/construir-iso.sh [pasta_de_trabalho]
# Resultado: <pasta>/gsd-<arch>.iso  (grave num pendrive com dd ou Ventoy)
set -euo pipefail
RAIZ_REPO=$(cd "$(dirname "$0")/.." && pwd)
# shellcheck disable=SC2034 # lido pelo comum.sh
GSD_CONF="$RAIZ_REPO/sistema/etc/gsd/gsd.conf"
# shellcheck source=../sistema/usr/local/lib/gsd/comum.sh
. "$RAIZ_REPO/sistema/usr/local/lib/gsd/comum.sh"

[ "$(id -u)" = 0 ] || gsd_morrer "rode como root"
for f in wget gpg tar chroot mount; do command -v "$f" >/dev/null || gsd_morrer "falta o programa: $f"; done
ARCH=$(gsd_arch) || gsd_morrer "arquitetura não suportada"
TRAB=$(realpath -m "${1:-$RAIZ_REPO/build}")
RFS="$TRAB/rootfs-$ARCH"
mkdir -p "$TRAB"

livre=$(gsd_livre_bytes "$TRAB")
MIN_GB="${GSD_MIN_ISO_GB:-16}"
gsd_log "espaço livre em $TRAB: $(gsd_humano "$livre") (mínimo ${MIN_GB} GB)"
if [ "$livre" -lt $(( MIN_GB * 1024 * 1024 * 1024 )) ]; then
	gsd_sem_espaco "(para gerar a ISO precisa de ${MIN_GB} GB livres em $TRAB, tem $(gsd_humano "$livre"))"
	exit 1
fi

desmontar() { for m in mnt/raiz-live run dev sys proc mnt/saida; do umount -R "$RFS/$m" 2>/dev/null || true; done; }
trap desmontar EXIT

# 1. Stage3 mais recente, com assinatura conferida
if [ ! -e "$RFS/etc/gentoo-release" ]; then
	URL=$(gsd_url_stage3 "$ARCH") || gsd_morrer "não consegui achar o stage3 mais recente"
	gsd_log "stage3: $URL"
	cd "$TRAB"
	wget -c "$URL" "$URL.asc"
	gpg --auto-key-locate=clear,nodefault,wkd --locate-key releng@gentoo.org
	gpg --verify "$(basename "$URL").asc" "$(basename "$URL")" || gsd_morrer "assinatura inválida"
	mkdir -p "$RFS"
	tar xpf "$(basename "$URL")" --xattrs-include='*.*' --numeric-owner -C "$RFS"
	rm -f "$(basename "$URL")" "$(basename "$URL").asc"
fi

# 2. Arquivos do GSD + marcador de live
# sem preservar o dono: no CI o repositório é do usuário do runner (uid 1001) e o /etc da ISO
# ficava com esse dono (polkit e systemd-tmpfiles recusavam: "unsafe path transition")
cp -a --no-preserve=ownership "$RAIZ_REPO/sistema/." "$RFS/"
# /opt/gsd: o mesmo start.py, em modo --convidado (tela do X -> site/TV/APK)
install -m 0755 "$RAIZ_REPO/start.py" "$RFS/opt/gsd/start.py"
cp "$RAIZ_REPO/iso/grub.cfg" "$RFS/root/gsd-grub.cfg"
touch "$RFS/etc/gsd/live"
cp -L /etc/resolv.conf "$RFS/etc/"
mkdir -p "$RFS/etc/portage/binrepos.conf" "$RFS/etc/portage/package.use" "$RFS/etc/portage/package.license" "$RFS/mnt/saida"
printf '[gentoobinhost]\npriority = 9999\nsync-uri = %s\n' "$(gsd_binhost "$ARCH")" >"$RFS/etc/portage/binrepos.conf/gentoobinhost.conf"
grep -q '# --- GSD ---' "$RFS/etc/portage/make.conf" || cat >>"$RFS/etc/portage/make.conf" <<EOF

# --- GSD ---
MAKEOPTS="-j$(nproc)"
FEATURES="\${FEATURES} getbinpkg binpkg-request-signature"
ACCEPT_LICENSE="-* @FREE @BINARY-REDISTRIBUTABLE"
USE="networkmanager"
EOF
gsd_portage_base "$RFS" "$ARCH"
# no live o initramfs é feito à mão (dracut + dmsquash-live), não pelo pacote do kernel
printf '%s\n' "sys-kernel/gentoo-kernel-bin -initramfs" "sys-fs/squashfs-tools xz" >"$RFS/etc/portage/package.use/gsd-live"

mount --types proc /proc "$RFS/proc"
mount --rbind /sys "$RFS/sys"; mount --make-rslave "$RFS/sys"
mount --rbind /dev "$RFS/dev"; mount --make-rslave "$RFS/dev"
mount --bind /run "$RFS/run"; mount --make-slave "$RFS/run"
mount --bind "$TRAB" "$RFS/mnt/saida"

case "$ARCH" in amd64) GRUB_PLAT="x86_64-efi i386-pc" ;; arm64) GRUB_PLAT="arm64-efi" ;; esac

# 3. Dentro do chroot: pacotes do live, usuário, autologin, initramfs, squashfs e ISO
cat >"$RFS/root/construir.sh" <<EOF
set -euo pipefail
source /etc/profile
emerge-webrsync -q
echo 'GRUB_PLATFORMS="$GRUB_PLAT"' >>/etc/portage/make.conf
emerge --getbinpkg --noreplace --quiet-build=y --ask=n \
	$GSD_PACOTES_BASE $GSD_PACOTES_OPT sys-kernel/dracut sys-fs/squashfs-tools dev-libs/libisoburn \
	sys-fs/mtools sys-fs/dosfstools sys-apps/gptfdisk
# tela de boot amigável: se não der para instalar, o boot só fica com as linhas de texto
emerge --getbinpkg --noreplace --quiet-build=y --ask=n $GSD_PACOTES_BOOT_BONITO || echo "AVISO: sem plymouth"
# /opt/gsd: serviços da tela, placa falsa travada, tema do plymouth
/opt/gsd/configurar
# usuário do live (sem senha, doas liberado para instalar)
id gentoo >/dev/null 2>&1 || useradd -m -G wheel,audio,video,portage -s /bin/bash gentoo
passwd -d gentoo
printf 'permit nopass gentoo\n' >/etc/doas.conf; chmod 0400 /etc/doas.conf
mkdir -p /etc/lightdm/lightdm.conf.d
printf '[Seat:*]\nautologin-user=gentoo\nautologin-session=xfce\n' >/etc/lightdm/lightdm.conf.d/50-gsd-live.conf
groupadd -f autologin; gpasswd -a gentoo autologin
sed -i 's/^DISPLAYMANAGER=.*/DISPLAYMANAGER="lightdm"/' /etc/conf.d/display-manager
for s in dbus elogind NetworkManager display-manager; do rc-update add \$s default || true; done
echo "$GSD_LOCALE UTF-8" >>/etc/locale.gen; locale-gen; eselect locale set "$GSD_LOCALE" || true
env-update  # aplica /etc/env.d/99gsd (GTK4 por software)
ln -sf "/usr/share/zoneinfo/$GSD_FUSO" /etc/localtime
sed -i 's/^keymap=.*/keymap="$GSD_TECLADO_TTY"/' /etc/conf.d/keymaps
# teclado também na tela gráfica do live (antes só o console de texto era ABNT2)
mkdir -p /etc/X11/xorg.conf.d
printf 'Section "InputClass"\n Identifier "teclado"\n MatchIsKeyboard "on"\n Option "XkbLayout" "$GSD_TECLADO_X"\nEndSection\n' >/etc/X11/xorg.conf.d/00-teclado.conf
# aviso na área de trabalho
mkdir -p /home/gentoo/Desktop
printf '[Desktop Entry]\nType=Application\nName=Instalar o Gentoo\nExec=gsd-instalar\nIcon=system-software-install\n' >/home/gentoo/Desktop/instalar-gentoo.desktop
chmod +x /home/gentoo/Desktop/instalar-gentoo.desktop
# a instalação abre sozinha ao entrar no live
printf '[Desktop Entry]\nType=Application\nName=Instalar o Gentoo\nExec=gsd-instalar\nNoDisplay=true\n' >/etc/xdg/autostart/gsd-instalar.desktop
chown -R gentoo:gentoo /home/gentoo
# initramfs que sabe dar boot em live (squashfs)
KVER=\$(ls /lib/modules | sort -V | tail -1)
dracut --force --no-hostonly --add "dmsquash-live" --kver "\$KVER" /boot/initramfs-live.img
# montar a árvore da ISO
I=/mnt/saida/iso-$ARCH; rm -rf "\$I"; mkdir -p "\$I/boot/grub" "\$I/LiveOS"
for k in /lib/modules/\$KVER/vmlinuz /usr/src/linux-\$KVER/arch/*/boot/bzImage /usr/src/linux-\$KVER/arch/*/boot/Image /boot/vmlinuz-\$KVER /boot/kernel-\$KVER; do
	[ -f "\$k" ] && { cp "\$k" "\$I/boot/vmlinuz"; break; }
done
[ -f "\$I/boot/vmlinuz" ] || { echo "kernel não encontrado" >&2; exit 1; }
cp /boot/initramfs-live.img "\$I/boot/initramfs"
# menu de boot gráfico: Normal / Recuperação (placa falsa) / Modo texto
cp /root/gsd-grub.cfg "\$I/boot/grub/grub.cfg"
python3 /opt/gsd/tema-grub "\$I/boot/grub/themes/gsd"
rm -rf /var/cache/binpkgs/* /var/cache/distfiles/* /var/tmp/portage
# squashfs-tools já vem no stage3 sem xz: reinstala com a opção nova; se não der, usa gzip
emerge --oneshot --newuse --getbinpkg --quiet-build=y --ask=n sys-fs/squashfs-tools || true
COMP=gzip; mksquashfs -help 2>&1 | grep -qw xz && COMP=xz
echo "compressão do squashfs: \$COMP"
# comprime uma visão "limpa" da raiz (bind sem /proc, /sys, /dev e /run montados)
mkdir -p /mnt/raiz-live; mount --bind / /mnt/raiz-live
mksquashfs /mnt/raiz-live "\$I/LiveOS/squashfs.img" -comp "\$COMP" -noappend -wildcards \
	-e 'mnt/*' 'tmp/*' 'var/tmp/*' 'var/cache/distfiles/*' 'var/cache/binpkgs/*' root/construir.sh root/gsd-grub.cfg
umount /mnt/raiz-live
grub-mkrescue -o /mnt/saida/gsd-$ARCH.iso "\$I" -- -volid GSD -compliance iso_9660_level=3
EOF
chroot "$RFS" /bin/bash /root/construir.sh
rm -f "$RFS/root/construir.sh" "$RFS/root/gsd-grub.cfg"
gsd_log "ISO pronta: $TRAB/gsd-$ARCH.iso"
