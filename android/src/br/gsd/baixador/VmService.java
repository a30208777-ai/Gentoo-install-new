package br.gsd.baixador;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.IBinder;

import java.io.File;
import java.io.IOException;
import java.util.List;

/** Roda o QEMU em primeiro plano (com notificação), usando a RAM e a CPU do celular. */
public class VmService extends Service {

    public static final String EXTRA_ISO = "iso";
    public static final String EXTRA_MEM = "mem";
    public static final String EXTRA_CPUS = "cpus";
    static final String CANAL = "vm";
    static final int NOTIF = 7;

    private static volatile Process processo;
    private Tela tela;         // print da tela pelo QMP do QEMU (versão de recuperação; sem VNC)
    private Vigia vigia;       // vigia a versão normal (/opt/gsd dentro do Gentoo)
    private PonteTela ponte;   // a tela no app e no Chrome: http://127.0.0.1:8090/
    private static volatile String ultimoErro = "";

    public static boolean rodando() {
        Process p = processo;
        if (p == null) return false;
        try {
            p.exitValue();
            return false;
        } catch (IllegalThreadStateException e) {
            return true;
        }
    }

    public static String ultimoErro() {
        return ultimoErro;
    }

    public static File pastaVm(android.content.Context c) {
        File d = new File(c.getFilesDir(), "vm");
        //noinspection ResultOfMethodCallIgnored
        d.mkdirs();
        return d;
    }

    public static File disco(android.content.Context c) {
        return new File(pastaVm(c), "disco.qcow2");
    }

    /** Saída de texto da máquina (firmware, GRUB, kernel do Gentoo). */
    public static File serial(android.content.Context c) {
        return new File(pastaVm(c), "boot.log");
    }

    public static File log(android.content.Context c) {
        return new File(pastaVm(c), "qemu.log");
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        primeiroPlano();
        if (intent == null || rodando()) return START_NOT_STICKY;
        String iso = intent.getStringExtra(EXTRA_ISO);
        long mem = intent.getLongExtra(EXTRA_MEM, 2048);
        int cpus = intent.getIntExtra(EXTRA_CPUS, 2);
        new Thread(() -> iniciar(iso == null ? null : new File(iso), mem, cpus), "qemu").start();
        return START_NOT_STICKY;
    }

    private void primeiroPlano() {
        NotificationManager nm = getSystemService(NotificationManager.class);
        if (Build.VERSION.SDK_INT >= 26) {
            nm.createNotificationChannel(new NotificationChannel(CANAL, "Máquina virtual",
                    NotificationManager.IMPORTANCE_LOW));
        }
        PendingIntent abrir = PendingIntent.getActivity(this, 0, new Intent(this, VmActivity.class),
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        Notification.Builder b = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(this, CANAL) : new Notification.Builder(this);
        Notification n = b.setContentTitle("Gentoo Sob Demanda ligado")
                .setContentText("Toque para ver a tela")
                .setSmallIcon(android.R.drawable.stat_sys_download_done)
                .setContentIntent(abrir)
                .setOngoing(true)
                .build();
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(NOTIF, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
        } else {
            startForeground(NOTIF, n);
        }
    }

    private void iniciar(File iso, long mem, int cpus) {
        File libs = new File(getApplicationInfo().nativeLibraryDir);
        File qemu = new File(libs, "libqemu_system_aarch64.so");
        File qemuImg = new File(libs, "libqemu_img.so");
        try {
            File fw = Ativos.firmware(this);
            File disco = disco(this);
            if (!disco.exists()) executar(Maquina.criarDisco(qemuImg, disco, 64), libs);
            List<String> cmd = Maquina.comando(qemu, fw, iso, disco, mem, cpus, serial(this));
            ProcessBuilder pb = new ProcessBuilder(cmd).redirectErrorStream(true)
                    .redirectOutput(log(this));
            pb.environment().put("LD_LIBRARY_PATH", libs.getPath());
            pb.environment().put("TMPDIR", getCacheDir().getPath());
            pb.environment().put("HOME", pastaVm(this).getPath());
            ultimoErro = "";
            processo = pb.start();
            ligarTela();
            int codigo = processo.waitFor();
            if (codigo != 0) ultimoErro = "O QEMU parou (código " + codigo + "). " + Ativos.fimDoLog(log(this));
        } catch (IOException | InterruptedException e) {
            ultimoErro = "Não consegui ligar a máquina virtual: " + e.getMessage();
        } finally {
            if (ponte != null) ponte.parar();
            if (tela != null) tela.fechar();
            if (vigia != null) vigia.ligado = false;
            processo = null;
            stopForeground(true);
            stopSelf();
        }
    }

    /** Liga a tela (print do QEMU + /opt do Gentoo) e abre a página em 127.0.0.1:8090. */
    private void ligarTela() {
        // o print vem por um FIFO (cano na memória): nada é gravado no armazenamento a cada quadro
        File cano = new File(getCacheDir(), "tela.ppm");
        boolean fifo;
        try {
            if (cano.exists() && !cano.delete()) throw new IOException("não apaguei o cano antigo");
            android.system.Os.mkfifo(cano.getPath(), 0600);
            fifo = true;
        } catch (IOException | android.system.ErrnoException e) {
            fifo = false; // sem FIFO: arquivo comum (funciona, só grava mais)
        }
        tela = new Tela("br", cano, fifo); // o Gentoo do GSD usa ABNT2
        vigia = new Vigia(Maquina.PORTA_OPT);
        Thread v = new Thread(vigia::rodar, "vigia");
        v.setDaemon(true);
        v.start();
        try (java.io.InputStream in = getAssets().open("tela/index.html")) {
            ponte = new PonteTela(tela, ServidorBytes.ler(in), PonteTela.PORTA, vigia);
            ponte.iniciar();
        } catch (IOException e) {
            ultimoErro = "Não consegui abrir a tela: " + e.getMessage();
            return;
        }
        Thread t = new Thread(() -> {
            try {
                tela.conectar("127.0.0.1", Maquina.PORTA_QMP, 60_000); // o QEMU demora um pouco para abrir o QMP
                tela.rodar();
            } catch (IOException e) {
                if (rodando()) ultimoErro = "A tela não conectou no QEMU: " + e.getMessage();
            }
        }, "tela-qmp");
        t.setDaemon(true);
        t.start();
    }

    /** Roda um comando curto (qemu-img) e espera. */
    static void executar(List<String> cmd, File libs) throws IOException, InterruptedException {
        ProcessBuilder pb = new ProcessBuilder(cmd).redirectErrorStream(true);
        pb.environment().put("LD_LIBRARY_PATH", libs.getPath());
        Process p = pb.start();
        String saida = Ativos.ler(p.getInputStream());
        if (p.waitFor() != 0) throw new IOException(saida.trim());
    }

    public static void desligar() {
        Process p = processo;
        if (p != null) p.destroy();
    }

    @Override
    public void onDestroy() {
        desligar();
        super.onDestroy();
    }
}
