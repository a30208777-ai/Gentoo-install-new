import br.gsd.baixador.Maquina;
import java.io.File;
import java.util.List;

/** Testes da linha de comando do QEMU e do tamanho da máquina virtual. */
public class TesteMaquina {
    static int falhas = 0;

    static void ok(boolean c, String nome) {
        System.out.println((c ? "ok   - " : "FALHA - ") + nome);
        if (!c) falhas++;
    }

    public static void main(String[] a) {
        long GB = 1024L * 1024 * 1024;
        ok(Maquina.memoriaMb(8 * GB) == 4096, "8 GB no celular -> 4 GB na VM");
        ok(Maquina.memoriaMb(6 * GB) == 3072, "6 GB -> 3 GB");
        ok(Maquina.memoriaMb(3 * GB) == 1536, "3 GB -> 1.5 GB");
        ok(Maquina.memoriaMb(GB) == 1024, "mínimo 1 GB");
        ok(Maquina.nucleos(8) == 4 && Maquina.nucleos(4) == 3 && Maquina.nucleos(1) == 1, "núcleos");

        List<String> c = Maquina.comando(new File("/lib/libqemu_system_aarch64.so"), new File("/fw/edk2-aarch64-code.fd"),
                new File("/d/gsd-arm64.iso"), new File("/vm/disco.qcow2"), 2048, 3);
        String s = String.join(" ", c);
        ok(c.get(0).equals("/lib/libqemu_system_aarch64.so"), "executa o QEMU do APK");
        ok(s.contains("-M virt") && s.contains("-cpu max") && s.contains("-m 2048M") && s.contains("-smp 3"), "máquina virt arm64 com RAM/CPU");
        ok(s.contains("-bios /fw/edk2-aarch64-code.fd") && s.contains("-L /fw"), "firmware UEFI");
        ok(s.contains("file=/d/gsd-arm64.iso") && s.contains("scsi-cd,drive=cd,bootindex=1"), "ISO como CD");
        ok(s.contains("id=hd,node-name=disco,"), "disco com nome (snapshots de cada passo)");
        ok(String.join(" ", Maquina.apagarSnapshot(new File("/q/qemu-img"), new File("/d/disco.qcow2"), "gsd-area"))
                .equals("/q/qemu-img snapshot -d gsd-area /d/disco.qcow2"), "apaga passo com qemu-img");
        ok(s.contains("file=/vm/disco.qcow2") && s.contains("bootindex=0"), "disco do usuário primeiro");
        ok(!s.contains("-vnc") && s.contains("-display none") && s.contains("-qmp tcp:127.0.0.1:4444,server=on,wait=off"),
                "sem VNC: print e toque pelo QMP, só no próprio celular");
        ok(s.contains("-device ramfb"), "ramfb: a tela já liga no firmware e no GRUB");
        ok(s.contains("-device virtio-gpu-pci,id=gpu"), "virtio-gpu: placa de vídeo de verdade para o Linux");
        ok(s.contains("hostfwd=tcp:127.0.0.1:8091-:8090"), "a porta do /opt (8090 do Gentoo) só no próprio celular");
        ok(!String.join(" ", Maquina.comando(new File("q"), new File("/fw/f"), null, new File("d"), 1024, 1)).contains("cdrom"),
                "sem ISO: só o disco");
        ok(String.join(" ", Maquina.comando(new File("q"), new File("/fw/f"), null, new File("d"), 1024, 1,
                new File("/vm/boot.log"))).contains("-chardev socket,id=serie,host=127.0.0.1,port=4445,server=on,wait=off,logfile=/vm/boot.log -serial chardev:serie"),
                "serial: log de boot em arquivo + comandos só pelo próprio celular");
        ok(String.join(" ", Maquina.criarDisco(new File("img"), new File("d.qcow2"), 64)).equals("img create -f qcow2 d.qcow2 64G"),
                "cria disco de 64 GB (cresce sob demanda)");
        ok(String.join(" ", Maquina.comprimir(new File("img"), new File("a"), new File("b"))).equals("img convert -c -O qcow2 a b"),
                "comprime antes de mandar para a nuvem");

        System.out.println(falhas == 0 ? "TODOS OS TESTES PASSARAM" : falhas + " FALHA(S)");
        System.exit(falhas == 0 ? 0 : 1);
    }
}
