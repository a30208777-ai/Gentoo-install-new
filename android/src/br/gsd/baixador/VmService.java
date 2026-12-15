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
    private static volatile String avisoEstado = ""; // inicialização salva: o que está acontecendo
    private volatile long inicioLog;   // onde começa, no boot.log, o boot atual (reinício = mesmo arquivo)
    private volatile int geracaoBoot;  // muda a cada reinício: o acompanhamento do boot antigo para
    private int reiniciosTelaPreta;    // reinícios automáticos por tela preta nesta vez que ligou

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

    public static String avisoEstado() {
        return avisoEstado;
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
        Estado estado = new Estado(pastaVm(this));
        try {
            File fw = Ativos.firmware(this);
            File disco = disco(this);
            if (!disco.exists()) executar(Maquina.criarDisco(qemuImg, disco, 64), libs);
            for (int tentativa = 0; tentativa < 2; tentativa++) {
                // continua da inicialização salva, se ela for desta mesma máquina
                String chave = Estado.chave(iso, disco, mem, cpus, versaoApp());
                boolean restaurar = estado.serve(chave);
                if (!restaurar && estado.existe()) estado.apagar(); // de outra ISO/disco/versão: não serve
                List<String> cmd = Maquina.comando(qemu, fw, iso, disco, mem, cpus, serial(this));
                if (restaurar) cmd.addAll(estado.argumentos());
                avisoEstado = restaurar ? "Continuando da inicialização salva (sem esperar o boot)." : "";
                ProcessBuilder pb = new ProcessBuilder(cmd).redirectErrorStream(true)
                        .redirectOutput(log(this));
                pb.environment().put("LD_LIBRARY_PATH", libs.getPath());
                pb.environment().put("TMPDIR", getCacheDir().getPath());
                pb.environment().put("HOME", pastaVm(this).getPath());
                ultimoErro = "";
                long inicio = System.currentTimeMillis();
                processo = pb.start();
                ligarTela();
                inicioLog = 0;
                reiniciosTelaPreta = 0;
                if (!restaurar) acompanharBoot(estado, iso, disco, mem, cpus, Estado.podeSalvar(iso, disco));
                vigiarTelaPreta(estado, iso, disco, mem, cpus, restaurar);
                int codigo = processo.waitFor();
                pararTela();
                if (restaurar && codigo != 0 && System.currentTimeMillis() - inicio < 120_000) {
                    // o estado salvo não carregou: apaga e liga do jeito normal
                    estado.apagar();
                    avisoEstado = "A inicialização salva não carregou; liguei do jeito normal.";
                    continue;
                }
                if (codigo != 0) ultimoErro = "O QEMU parou (código " + codigo + "). " + Ativos.fimDoLog(log(this));
                break;
            }
        } catch (IOException | InterruptedException e) {
            ultimoErro = "Não consegui ligar a máquina virtual: " + e.getMessage();
        } finally {
            pararTela();
            processo = null;
            stopForeground(true);
            stopSelf();
        }
    }

    private void pararTela() {
        if (ponte != null) ponte.parar();
        if (tela != null) tela.fechar();
        if (vigia != null) vigia.ligado = false;
        ponte = null;
        tela = null;
        vigia = null;
    }

    private long versaoApp() {
        try {
            return getPackageManager().getPackageInfo(getPackageName(), 0).lastUpdateTime;
        } catch (android.content.pm.PackageManager.NameNotFoundException e) {
            return 0;
        }
    }

    /**
     * Acompanha o boot. Se o login apareceu e a área de trabalho não ligou em 2 minutos, o app
     * digita pela serial os comandos que ligam (placa falsa se precisar + lightdm). Quando o Gentoo
     * termina de ligar (a área de trabalho responde, ou o login apareceu há uns minutos), grava o
     * estado inteiro da máquina: da próxima vez ela continua dali em segundos.
     */
    private void acompanharBoot(Estado estado, File iso, File disco, long mem, int cpus, boolean salvar) {
        Process meu = processo;
        int geracao = geracaoBoot;
        Thread t = new Thread(() -> {
            long loginEm = 0, comandosEm = 0;
            boolean usuarioVisto = false;
            while (processo == meu && rodando() && geracao == geracaoBoot) {
                dormir(5000);
                Tela tl = tela;
                if (tl == null || !tl.vivo) continue;
                boolean normal = vigia != null && "normal".equals(vigia.modo);
                if (loginEm == 0 && logDoBoot(3000).contains("login:")) {
                    loginEm = System.currentTimeMillis();
                }
                long agora = System.currentTimeMillis();
                // 10 s depois do login aparecer: se ninguém entrou na área de trabalho, escolhe o
                // usuário digitando "gentoo" + Enter na tela. Confere antes pela serial, porque com a
                // sessão já aberta o Enter cairia na janela "Instalar o Gentoo" (o OK apaga o disco)
                if (loginEm != 0 && !usuarioVisto && agora - loginEm > 10_000) {
                    usuarioVisto = true;
                    try {
                        int n = Serie.sessoes(Serie.executar("127.0.0.1", Maquina.PORTA_SERIE, Serie.VER_SESSAO, 4000));
                        if (n == 0) {
                            avisoEstado = "Escolhendo o usuário: digitando gentoo + Enter...";
                            for (char ch : "gentoo".toCharArray()) tl.digitar(String.valueOf(ch));
                            tl.digitar("\n");
                        }
                    } catch (IOException e) {
                        // sem serial: não arrisca digitar às cegas
                    }
                    continue;
                }
                if (!normal && loginEm != 0 && comandosEm == 0 && agora - loginEm > 120_000) {
                    comandosEm = agora;
                    avisoEstado = "A área de trabalho não ligou sozinha: digitando os comandos que ligam...";
                    try {
                        Serie.digitar("127.0.0.1", Maquina.PORTA_SERIE, Serie.LIGAR_AREA_DE_TRABALHO, 6000);
                        avisoEstado = "Comandos digitados: a área de trabalho deve aparecer em uns minutos.";
                    } catch (IOException e) {
                        avisoEstado = "Não consegui digitar os comandos da área de trabalho: " + e.getMessage();
                    }
                    continue;
                }
                if (!salvar) {
                    if (normal || comandosEm != 0) return; // nada mais a fazer
                    continue;
                }
                // espera a área de trabalho; sem ela, salva uns minutos depois do login/comandos
                if (!normal && (loginEm == 0 || agora - Math.max(loginEm + 60_000, comandosEm) < 300_000)) continue;
                if (normal) dormir(20_000); // a área de trabalho termina de abrir
                if (tl.placaAtiva && tl.preta()) continue; // não salva uma tela preta
                if (geracao != geracaoBoot) return;
                if (processo != meu || !Estado.podeSalvar(iso, disco)) return;
                long livre = new android.os.StatFs(pastaVm(this).getPath()).getAvailableBytes();
                if (livre < (mem + 512) * Maquina.MB) {
                    avisoEstado = "Sem espaço no celular para salvar a inicialização (precisa de uns "
                            + Escolha.humano((mem + 512) * Maquina.MB) + ").";
                    return;
                }
                avisoEstado = "Salvando a inicialização (a máquina pausa alguns segundos)...";
                try {
                    //noinspection ResultOfMethodCallIgnored
                    estado.temporario().delete();
                    String erro = tl.salvarEstado(estado.temporario(), 15 * 60_000);
                    if (erro == null) {
                        estado.confirmar(Estado.chave(iso, disco, mem, cpus, versaoApp()));
                        avisoEstado = "Inicialização salva: da próxima vez o Gentoo liga em segundos.";
                    } else {
                        estado.apagar();
                        avisoEstado = "Não consegui salvar a inicialização: " + erro;
                    }
                } catch (IOException e) {
                    estado.apagar();
                    avisoEstado = "Não consegui salvar a inicialização: " + e.getMessage();
                }
                return;
            }
        }, "guardar-inicializacao");
        t.setDaemon(true);
        t.start();
    }

    /** O fim do boot.log, só do boot atual (depois de um reinício o arquivo continua o mesmo). */
    private String logDoBoot(int bytes) {
        try (java.io.RandomAccessFile f = new java.io.RandomAccessFile(serial(this), "r")) {
            long ini = Math.max(Math.min(inicioLog, f.length()), f.length() - bytes);
            f.seek(ini);
            byte[] b = new byte[(int) (f.length() - ini)];
            f.readFully(b);
            return new String(b, "UTF-8");
        } catch (IOException e) {
            return "";
        }
    }

    /**
     * Depois que termina de carregar, olha a tela: se ficar preta 3 minutos seguidos (sem a pessoa
     * mexer) nos primeiros 12 minutos, inicia de novo os protocolos do GSD (gsd-placa, área de
     * trabalho, gsd-tela, gsd-vigia) pela serial; se continuar preta mais 3 minutos, avisa
     * "Reiniciando" e reinicia a máquina — volta a tela de carregamento e os passos do GSD. No máximo 2 vezes; depois só avisa. Só olha a placa de
     * verdade (virtio-gpu): com a placa falsa a tela do QEMU é sempre preta.
     */
    private void vigiarTelaPreta(Estado estado, File iso, File disco, long mem, int cpus, boolean restaurado) {
        Process meu = processo;
        int geracao = geracaoBoot;
        Thread t = new Thread(() -> {
            long prontoEm = 0, pretaDesde = 0, protocolosEm = 0;
            while (processo == meu && rodando() && geracao == geracaoBoot) {
                dormir(5000);
                Tela tl = tela;
                if (tl == null || !tl.vivo) continue;
                long agora = System.currentTimeMillis();
                if (prontoEm == 0) {
                    if (vigia != null && "normal".equals(vigia.modo)) prontoEm = agora;
                    continue;
                }
                if (agora - prontoEm > 12 * 60_000) return; // só logo depois de ligar
                if (!tl.placaAtiva || !tl.preta() || agora - tl.ultimaEntrada() < 30_000) {
                    pretaDesde = 0;
                    continue;
                }
                if (pretaDesde == 0) pretaDesde = agora;
                if (agora - pretaDesde < 180_000) continue;
                if (protocolosEm == 0) { // 1º: os passos do GSD de novo (placa, área de trabalho, gsd-tela)
                    protocolosEm = agora;
                    pretaDesde = 0;
                    avisoEstado = "Tela preta por 3 minutos: iniciando os protocolos do GSD (gsd-tela,"
                            + " gsd-placa, área de trabalho, gsd-vigia)...";
                    try {
                        Serie.digitar("127.0.0.1", Maquina.PORTA_SERIE, Serie.PROTOCOLOS_GSD, 6000);
                    } catch (IOException e) {
                        avisoEstado = "Não consegui iniciar os protocolos do GSD: " + e.getMessage();
                    }
                    continue;
                }
                // 2º: continuou preta mais 3 minutos depois dos protocolos -> reinicia
                if (reiniciosTelaPreta >= 2) {
                    avisoEstado = "A tela continua preta depois de 2 reinícios. Tente \"Esquecer a inicialização"
                            + " salva\" ou mande um print.";
                    return;
                }
                reiniciosTelaPreta++;
                if (restaurado) estado.apagar(); // a inicialização salva levou à tela preta: não serve
                avisoEstado = "Reiniciando: a tela ficou preta por 3 minutos depois de ligar ("
                        + reiniciosTelaPreta + "ª vez).";
                try {
                    inicioLog = serial(this).length();
                    geracaoBoot++;
                    if (ponte != null) ponte.novoBoot();
                    if (vigia != null) vigia.modo = "iniciando";
                    tl.reiniciar();
                } catch (IOException e) {
                    avisoEstado = "Não consegui reiniciar a máquina: " + e.getMessage();
                    return;
                }
                acompanharBoot(estado, iso, disco, mem, cpus, Estado.podeSalvar(iso, disco));
                vigiarTelaPreta(estado, iso, disco, mem, cpus, false);
                return;
            }
        }, "tela-preta");
        t.setDaemon(true);
        t.start();
    }

    private static void dormir(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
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
        tela.temPlaca = true; // a virtio-gpu (Maquina.PLACA): o print vem dela quando o Linux a liga
        vigia = new Vigia(Maquina.PORTA_OPT);
        Thread v = new Thread(vigia::rodar, "vigia");
        v.setDaemon(true);
        v.start();
        try (java.io.InputStream in = getAssets().open("tela/index.html")) {
            ponte = new PonteTela(tela, ServidorBytes.ler(in), PonteTela.PORTA, vigia);
            ponte.serial = serial(this);
            ponte.avisoBoot = () -> avisoEstado;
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
