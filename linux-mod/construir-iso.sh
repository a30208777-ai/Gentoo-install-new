#!/bin/bash
# construir-iso.sh — gera a ISO do "Linux mod" do GSD: Debian mínimo (trixie) ao vivo, com
# área de trabalho leve (LXDE: openbox + lxpanel + pcmanfm). O Gentoo NÃO liga no boot:
#   /            o Linux mod (Debian)
#   /linux-mod   todos os arquivos do GSD (botões, /opt/gsd, dados compartilhados)
#   /GENTOO      o Gentoo sob demanda (baixado quando a pessoa aperta o botão)
# Uso (como root, em Linux amd64 ou arm64 com internet, ~8 GB livres):
#   sudo ./linux-mod/construir-iso.sh [pasta_de_trabalho]
# Resultado: <pasta>/gsd-<arch>.iso
set -euo pipefail
RAIZ_REPO=$(cd "$(dirname "$0")/.." && pwd)
SUITE=${GSD_DEBIAN:-trixie}
ESPELHO=${GSD_ESPELHO_DEBIAN:-https://deb.debian.org/debian}

log() { printf '[linux-mod] %s\n' "$*" >&2; }
morrer() { log "ERRO: $*"; exit 1; }
[ "$(id -u)" = 0 ] || morrer "rode como root"
command -v debootstrap >/dev/null || morrer "falta o debootstrap (apt install debootstrap)"
case "$(uname -m)" in
	x86_64) ARCH=amd64; KERNEL=linux-image-amd64; GRUB="grub-efi-amd64-bin grub-pc-bin" ;;
	aarch64 | arm64) ARCH=arm64; KERNEL=linux-image-arm64; GRUB="grub-efi-arm64-bin" ;;
	*) morrer "arquitetura não suportada: $(uname -m)" ;;
esac
TRAB=$(realpath -m "${1:-$RAIZ_REPO/build}")
RFS="$TRAB/linux-mod-$ARCH"
mkdir -p "$TRAB"

desmontar() { for m in mnt/saida run dev/pts dev sys proc; do umount -l "$RFS/$m" 2>/dev/null || true; done; }
trap desmontar EXIT

# 1. Debian mínimo
if [ ! -x "$RFS/usr/bin/apt-get" ]; then
	rm -rf "$RFS"
	log "debootstrap $SUITE ($ARCH)"
	debootstrap --variant=minbase --arch="$ARCH" "$SUITE" "$RFS" "$ESPELHO"
fi
printf 'deb %s %s main contrib non-free-firmware\ndeb %s %s-updates main contrib non-free-firmware\ndeb https://deb.debian.org/debian-security %s-security main contrib non-free-firmware\n' \
	"$ESPELHO" "$SUITE" "$ESPELHO" "$SUITE" "$SUITE" >"$RFS/etc/apt/sources.list"

# 2. Arquivos do GSD: tudo do Linux mod em /linux-mod (sem preservar o dono do repositório)
cp -a --no-preserve=ownership "$RAIZ_REPO/linux-mod/raiz/." "$RFS/"
install -m 0755 "$RAIZ_REPO/start.py" "$RFS/linux-mod/gsd/start.py"
install -m 0755 "$RAIZ_REPO/sistema/opt/gsd/gsd-vigia" "$RFS/linux-mod/gsd/gsd-vigia"
# o vigia do Gentoo conhece a sessão do XFCE; aqui a sessão é a do LXDE
sed -i 's/pgrep -x xfce4-session/pgrep -x "xfce4-session|lxsession"/; s/xfce4-session|xfwm4/xfce4-session|lxsession|openbox|lxpanel|pcmanfm|lxpolkit|xfwm4/' \
	"$RFS/linux-mod/gsd/gsd-vigia"
cp "$RAIZ_REPO/sistema/usr/local/lib/gsd/comum.sh" "$RFS/linux-mod/lib/comum.sh"
install -m 0755 "$RAIZ_REPO/sistema/usr/local/sbin/gsd-instalar-base" "$RFS/linux-mod/bin/gsd-instalar-base"
cp "$RAIZ_REPO/sistema/etc/gsd/gsd.conf" "$RFS/linux-mod/lib/gsd.conf"
# o que vai junto para o Gentoo (instalado no disco ou sob demanda): os arquivos do GSD do Gentoo
mkdir -p "$RFS/linux-mod/sistema-gentoo"
cp -a --no-preserve=ownership "$RAIZ_REPO/sistema/." "$RFS/linux-mod/sistema-gentoo/"
install -m 0755 "$RAIZ_REPO/start.py" "$RFS/linux-mod/sistema-gentoo/opt/gsd/start.py"
rm -rf "$RFS/linux-mod/sistema-gentoo/opt/gsd/__pycache__" "$RFS/linux-mod/gsd/__pycache__"
chmod 0755 "$RFS"/linux-mod/bin/* "$RFS"/linux-mod/gsd/*
cp "$RAIZ_REPO/linux-mod/grub.cfg" "$RFS/root/gsd-grub.cfg"
cp -L /etc/resolv.conf "$RFS/etc/resolv.conf"
mkdir -p "$RFS/mnt/saida"

mount -t proc proc "$RFS/proc"
mount --rbind /sys "$RFS/sys"; mount --make-rslave "$RFS/sys"
mount --bind /dev "$RFS/dev"; mount --bind /dev/pts "$RFS/dev/pts"
mount -t tmpfs tmpfs "$RFS/run"
mount --bind "$TRAB" "$RFS/mnt/saida"

# 3. Dentro do chroot: pacotes, usuário, autologin, serviços, squashfs e ISO
cat >"$RFS/root/construir.sh" <<EOF
set -euo pipefail
export DEBIAN_FRONTEND=noninteractive LC_ALL=C.UTF-8
# o live não pode ligar serviços durante a montagem
printf '#!/bin/sh\nexit 101\n' >/usr/sbin/policy-rc.d; chmod +x /usr/sbin/policy-rc.d
apt-get update
apt-get install -y --no-install-recommends \
	$KERNEL live-boot systemd-sysv dbus-user-session udev kmod locales keyboard-configuration console-setup tzdata \
	xserver-xorg-core xserver-xorg-input-libinput xserver-xorg-video-fbdev xserver-xorg-video-dummy xinit \
	lightdm lightdm-gtk-greeter openbox lxpanel lxsession lxde-common pcmanfm lxterminal lxappearance lxrandr lxde-icon-theme \
	adwaita-icon-theme gnome-themes-extra fonts-dejavu-core librsvg2-common \
	firefox-esr firefox-esr-l10n-pt-br \
	network-manager network-manager-gnome iproute2 iputils-ping ca-certificates wget curl \
	opendoas sudo zenity libnotify-bin notification-daemon x11-apps x11-xserver-utils xdotool wmctrl \
	python3 gnupg xz-utils zstd bzip2 tar rsync e2fsprogs dosfstools fdisk gdisk parted util-linux mtools xorriso \
	squashfs-tools $GRUB procps psmisc less nano htop
# firmware livre e os drivers de vídeo do kernel (virtio-gpu, bochs, qxl, cirrus...) dentro do initramfs,
# para a placa aparecer cedo, antes da área de trabalho
printf '%s\n' virtio_pci virtio_gpu virtio_blk virtio_scsi virtio_net drm drm_kms_helper bochs qxl cirrus simpledrm >>/etc/initramfs-tools/modules
rm -f /usr/sbin/policy-rc.d

# idioma, fuso e teclado (os mesmos do Gentoo)
sed -i 's/^# *pt_BR.UTF-8/pt_BR.UTF-8/' /etc/locale.gen; locale-gen
printf 'LANG=pt_BR.UTF-8\n' >/etc/default/locale
ln -sf /usr/share/zoneinfo/America/Sao_Paulo /etc/localtime; echo America/Sao_Paulo >/etc/timezone
printf 'XKBMODEL="abnt2"\nXKBLAYOUT="br"\nXKBVARIANT=""\nXKBOPTIONS=""\nBACKSPACE="guess"\n' >/etc/default/keyboard
echo linux-mod >/etc/hostname; printf '127.0.0.1 localhost\n127.0.1.1 linux-mod\n' >/etc/hosts

# usuário do live: "gentoo", sem senha, doas liberado (o APK entra por ele pela serial)
id gentoo >/dev/null 2>&1 || useradd -m -u 1000 -G sudo,audio,video,netdev,plugdev,users -s /bin/bash gentoo
passwd -d gentoo
printf 'permit nopass gentoo\npermit nopass root\n' >/etc/doas.conf; chmod 0400 /etc/doas.conf
printf 'gentoo ALL=(ALL) NOPASSWD: ALL\n' >/etc/sudoers.d/gentoo; chmod 0440 /etc/sudoers.d/gentoo
groupadd -f autologin; gpasswd -a gentoo autologin
mkdir -p /etc/lightdm/lightdm.conf.d
printf '[Seat:*]\nautologin-user=gentoo\nautologin-user-timeout=0\nautologin-session=gsd\nuser-session=gsd\n' >/etc/lightdm/lightdm.conf.d/50-gsd-live.conf
# compatibilidade com os comandos que o APK manda pela serial (feitos para o Gentoo/OpenRC)
ln -sfn /linux-mod/gsd /opt/gsd
ln -sf /linux-mod/bin/rc-service /usr/local/bin/rc-service
ln -sf /linux-mod/gsd/gsd-placa /usr/local/bin/gsd-placa
for b in /linux-mod/bin/gsd-*; do ln -sf "\$b" /usr/local/bin/; done
# área de trabalho do usuário (ícones e painel) + lista dos pacotes da base
/linux-mod/bin/gsd-area-de-trabalho /home/gentoo
apt-mark showmanual | sort >/linux-mod/lib/programas-base.lista
systemctl enable NetworkManager lightdm gsd-dados gsd-placa gsd-tela gsd-vigia gsd-programas gsd-rede-cedo
systemctl set-default graphical.target
# boot mais rápido: no live o /usr nunca muda, então não refaz o cache das bibliotecas
# nem o catálogo do journal a cada boot (já ficam prontos aqui)
ldconfig; journalctl --update-catalog || true
systemctl mask ldconfig.service systemd-journal-catalog-update.service systemd-update-done.service
# a serial do QEMU (onde o APK digita) entra sozinha no prompt de login
systemctl enable serial-getty@ttyAMA0.service serial-getty@ttyS0.service 2>/dev/null || true
apt-get clean; rm -rf /var/lib/apt/lists/* /var/cache/apt/*.bin /tmp/* /var/tmp/*
# chave do Gentoo (releng) para conferir o stage3 do botão "Gentoo sob demanda"
gpg --homedir /linux-mod/lib/gnupg --batch --auto-key-locate=clear,nodefault,wkd --locate-key releng@gentoo.org \
	|| echo "AVISO: sem a chave do Gentoo (vai ser buscada na hora)"

update-initramfs -u -k all
I=/mnt/saida/iso-linux-mod-$ARCH; rm -rf "\$I"; mkdir -p "\$I/live" "\$I/boot/grub"
cp "\$(ls /boot/vmlinuz-* | sort -V | tail -1)" "\$I/live/vmlinuz"
cp "\$(ls /boot/initrd.img-* | sort -V | tail -1)" "\$I/live/initrd.img"
cp /root/gsd-grub.cfg "\$I/boot/grub/grub.cfg"
python3 /linux-mod/sistema-gentoo/opt/gsd/tema-grub "\$I/boot/grub/themes/gsd" || echo "AVISO: sem tema do GRUB"
mksquashfs / "\$I/live/filesystem.squashfs" -comp xz -noappend -wildcards \
	-e 'proc/*' 'sys/*' 'dev/*' 'run/*' 'tmp/*' 'mnt/*' 'var/tmp/*' 'var/cache/apt/archives/*.deb' root/construir.sh root/gsd-grub.cfg boot/initrd.img-*
mkdir -p "\$I/live" && touch "\$I/live/GSD-LINUX-MOD"
grub-mkrescue -o /mnt/saida/gsd-$ARCH.iso "\$I" -- -volid GSD -compliance iso_9660_level=3
EOF
chroot "$RFS" /bin/bash /root/construir.sh
rm -f "$RFS/root/construir.sh" "$RFS/root/gsd-grub.cfg"
log "ISO pronta: $TRAB/gsd-$ARCH.iso ($(du -h "$TRAB/gsd-$ARCH.iso" | cut -f1))"
