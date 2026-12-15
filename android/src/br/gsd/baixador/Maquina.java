package br.gsd.baixador;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/** Monta a linha de comando do QEMU (sem nada de Android: testável na JVM). */
public final class Maquina {

    public static final long MB = 1024L * 1024;
    /** QMP do QEMU (só no celular): print da tela e toque/teclado, sem VNC. */
    public static final int PORTA_QMP = 4444;
    /** Porta do celular que o QEMU repassa para a 8090 do Gentoo (o /opt/gsd, a versão normal). */
    public static final int PORTA_OPT = 8091;
    public static final int PORTA_SERIE = 4445;
    /** id da virtio-gpu no QEMU (o screendump pede a tela dela por esse nome) */
    public static final String PLACA = "gpu";

    /** Nome do disco dentro do QEMU (os snapshots gravam a memória nele). */
    static final String NO_DISCO = "disco";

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
        // sem a proteção de ponteiros (PAC) emulada: ela é lenta no TCG e, depois de continuar
        // de uma inicialização salva, derrubava o kernel ("FPAC: Fatal exception")
        c.add("-cpu");
        c.add("max,pauth=off");
        c.add("-accel");
        c.add("tcg,thread=multi,tb-size=256");
        c.add("-smp");
        c.add(String.valueOf(cpus));
        c.add("-m");
        c.add(memMb + "M");
        c.add("-bios");
        c.add(firmware.getPath());
        // tela, teclado e mouse (tablet = mouse absoluto, funciona bem no toque).
        // ramfb: a tela já funciona no firmware, no GRUB e no boot ("Display output is not active"
        // era a virtio-gpu, que só liga quando o driver do Linux carrega)
        c.add("-device");
        c.add("ramfb");
        // a placa de vídeo "de verdade" para o Linux (virtio-gpu): com ela o Gentoo tem /dev/dri e a
        // área de trabalho liga sem a placa falsa. O app mostra a que estiver ativa (Tela.print)
        c.add("-device");
        c.add("virtio-gpu-pci,id=" + PLACA);
        c.add("-device");
        c.add("qemu-xhci");
        c.add("-device");
        c.add("usb-kbd");
        c.add("-device");
        c.add("usb-tablet");
        // disco do usuário primeiro: se ainda estiver vazio, o UEFI cai no CD (a ISO)
        c.add("-drive");
        // node-name: o nome que os snapshots de cada passo usam (memória + disco juntos)
        c.add("if=none,id=hd,node-name=" + NO_DISCO + ",format=qcow2,cache=writeback,discard=unmap,file=" + disco.getPath());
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
        // internet (NAT do próprio QEMU) + a porta do /opt/gsd (versão normal da tela), só no celular
        c.add("-netdev");
        c.add("user,id=rede,hostfwd=tcp:127.0.0.1:" + PORTA_OPT + "-:8090");
        c.add("-device");
        c.add("virtio-net-pci,netdev=rede");
        // sem VNC: o app pede o print da tela ao próprio QEMU (QMP), só no celular
        c.add("-display");
        c.add("none");
        c.add("-qmp");
        c.add("tcp:127.0.0.1:" + PORTA_QMP + ",server=on,wait=off");
        if (serial != null) { // o log de boot: dá para ver se está andando enquanto a tela não liga
            // a serial também recebe comandos (Serie): socket local + o log no arquivo
            c.add("-chardev");
            c.add("socket,id=serie,host=127.0.0.1,port=" + PORTA_SERIE + ",server=on,wait=off,logfile="
                    + serial.getPath());
            c.add("-serial");
            c.add("chardev:serie");
        }
        c.add("-monitor");
        c.add("none");
        return c;
    }

    /** Apaga um snapshot (passo salvo) do disco com a máquina desligada. */
    public static List<String> apagarSnapshot(File qemuImg, File disco, String tag) {
        List<String> c = new ArrayList<>();
        c.add(qemuImg.getPath());
        c.add("snapshot");
        c.add("-d");
        c.add(tag);
        c.add(disco.getPath());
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
