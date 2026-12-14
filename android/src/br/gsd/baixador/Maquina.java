package br.gsd.baixador;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/** Monta a linha de comando do QEMU (sem nada de Android: testável na JVM). */
public final class Maquina {

    public static final int PORTA_WEBSOCKET = 5700;
    public static final long MB = 1024L * 1024;

    private Maquina() {
    }

    /** Memória da máquina virtual: metade da RAM do celular, entre 1 GB e 4 GB, múltipla de 256 MB. */
    public static long memoriaMb(long ramCelular) {
        long metade = ramCelular / 2 / MB;
        long m = Math.max(1024, Math.min(4096, metade));
        return m / 256 * 256;
    }

    /** Núcleos: deixa um livre para o Android, no máximo 4 (mais que isso o QEMU sem KVM não ganha). */
    public static int nucleos(int doCelular) {
        return Math.max(1, Math.min(4, doCelular - 1));
    }

    public static List<String> comando(File qemu, File firmware, File iso, File disco, long memMb, int cpus) {
        return comando(qemu, firmware, iso, disco, memMb, cpus, null);
    }

    /** @param serial arquivo onde fica a saída de texto da máquina (firmware, GRUB, kernel), ou null */
    public static List<String> comando(File qemu, File firmware, File iso, File disco, long memMb, int cpus,
                                       File serial) {
        List<String> c = new ArrayList<>();
        c.add(qemu.getPath());
        c.add("-name");
        c.add("Gentoo Sob Demanda");
        c.add("-L");
        c.add(firmware.getParent());
        c.add("-M");
        c.add("virt");
        c.add("-cpu");
        c.add("max");
        c.add("-accel");
        c.add("tcg,thread=multi,tb-size=256");
        c.add("-smp");
        c.add(String.valueOf(cpus));
        c.add("-m");
        c.add(memMb + "M");
        c.add("-bios");
        c.add(firmware.getPath());
        // tela, teclado e mouse (tablet = mouse absoluto, funciona bem no toque)
        c.add("-device");
        c.add("virtio-gpu-pci");
        c.add("-device");
        c.add("qemu-xhci");
        c.add("-device");
        c.add("usb-kbd");
        c.add("-device");
        c.add("usb-tablet");
        // disco do usuário primeiro: se ainda estiver vazio, o UEFI cai no CD (a ISO)
        c.add("-drive");
        c.add("if=none,id=hd,format=qcow2,cache=writeback,discard=unmap,file=" + disco.getPath());
        c.add("-device");
        c.add("virtio-blk-pci,drive=hd,bootindex=0");
        if (iso != null) {
            c.add("-device");
            c.add("virtio-scsi-pci,id=scsi");
            c.add("-drive");
            c.add("if=none,id=cd,media=cdrom,readonly=on,file=" + iso.getPath());
            c.add("-device");
            c.add("scsi-cd,drive=cd,bootindex=1");
        }
        // internet (NAT do próprio QEMU)
        c.add("-netdev");
        c.add("user,id=rede");
        c.add("-device");
        c.add("virtio-net-pci,netdev=rede");
        // a tela vai para o app por VNC + websocket (noVNC), só no próprio celular
        c.add("-vnc");
        c.add(String.format(Locale.ROOT, "127.0.0.1:0,websocket=127.0.0.1:%d", PORTA_WEBSOCKET));
        if (serial != null) { // o log de boot: dá para ver se está andando enquanto a tela não liga
            c.add("-serial");
            c.add("file:" + serial.getPath());
        }
        c.add("-monitor");
        c.add("none");
        return c;
    }

    public static List<String> criarDisco(File qemuImg, File disco, int gigas) {
        List<String> c = new ArrayList<>();
        c.add(qemuImg.getPath());
        c.add("create");
        c.add("-f");
        c.add("qcow2");
        c.add(disco.getPath());
        c.add(gigas + "G");
        return c;
    }

    /** Comprime o disco antes de mandar para a nuvem (só o que foi usado ocupa espaço). */
    public static List<String> comprimir(File qemuImg, File disco, File saida) {
        List<String> c = new ArrayList<>();
        c.add(qemuImg.getPath());
        c.add("convert");
        c.add("-c");
        c.add("-O");
        c.add("qcow2");
        c.add(disco.getPath());
        c.add(saida.getPath());
        return c;
    }
}
