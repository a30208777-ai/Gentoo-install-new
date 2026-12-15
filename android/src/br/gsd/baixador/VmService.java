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
    private static volatile String avisoEstado = ""; // estado salvo: o que está acontecendo
    private static volatile VmService instancia;
    private static volatile boolean desligando;
    private volatile Estado estado;
    private volatile String chaveAtual = "";
    private volatile long memAtual = 2048;
    private volatile boolean hibernou;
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
        instancia = this;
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
                // continua do último passo salvo, se ele for desta máquina (e não voltar arquivo da pessoa)
                String chave = Estado.chave(iso, mem, cpus, versaoApp());
                String passo = estado.passoQueServe(chave, disco);
                if (passo == null && estado.existe()) { // não serve mais: apaga os passos velhos do disco
                    apagarSnapshots(this);
                    estado.apagar();
                }
                List<String> cmd = Maquina.comando(qemu, fw, iso, disco, mem, cpus, serial(this));
                if (passo != null) cmd.addAll(Estado.argumentos(passo));
                avisoEstado = passo != null ? "Continuando do passo salvo: " + Estado.nome(passo) + "." : "";
                ProcessBuilder pb = new ProcessBuilder(cmd).redirectErrorStream(true)
                        .redirectOutput(log(this));
                pb.environment().put("LD_LIBRARY_PATH", libs.getPath());
                pb.environment().put("TMPDIR", getCacheDir().getPath());
                pb.environment().put("HOME", pastaVm(this).getPath());
                ultimoErro = "";
                long inicio = System.currentTimeMillis();
                this.estado = estado;
                chaveAtual = chave;
                memAtual = mem;
                hibernou = false;
                processo = pb.start();
                ligarTela();
                inicioLog = 0;
                reiniciosTelaPreta = 0;
                if (passo != null && !"linux".equals(passo)) arrumarDepoisDeVoltar();
                acompanharBoot(passo);
                vigiarTelaPreta(passo != null);
                int codigo = processo.waitFor();
                pararTela();
                if (hibernou) estado.carimbarDisco(disco); // o disco ficou assim: da próxima vez continua daqui
                if (passo != null && codigo != 0 && System.currentTimeMillis() - inicio < 120_000) {
                    // o passo salvo não carregou: apaga e liga do jeito normal
                    apagarSnapshots(this);
                    estado.apagar();
                    avisoEstado = "O passo salvo não carregou; liguei do jeito normal.";
                    continue;
                }
                if (codigo != 0 && !hibernou) ultimoErro = "O QEMU parou (código " + codigo + "). " + Ativos.fimDoLog(log(this));
                break;
            }
        } catch (IOException | InterruptedException e) {
            ultimoErro = "Não consegui ligar a máquina virtual: " + e.getMessage();
        } finally {
            pararTela();
            processo = null;
            instancia = null;
            stopForeground(true);
            stopSelf();
        }
    }

    /** Apaga do disco todos os passos salvos (com a máquina desligada). */
    static void apagarSnapshots(android.content.Context c) {
        File libs = new File(c.getApplicationInfo().nativeLibraryDir);
        File qemuImg = new File(libs, "libqemu_img.so");
        for (String p : Estado.PASSOS) {
            try {
                executar(Maquina.apagarSnapshot(qemuImg, disco(c), Estado.tag(p)), libs);
            } catch (IOException | InterruptedException e) {
                // esse passo não estava salvo
            }
        }
    }

    /**
     * Terminou um passo: salva (memória + disco do mesmo instante) e apaga o passo anterior.
     * A máquina pausa só enquanto grava. Devolve true se salvou.
     */
    private boolean salvarPasso(Tela tl, String passo) {
        File disco = disco(this);
        long livre = new android.os.StatFs(pastaVm(this).getPath()).getAvailableBytes();
        if (livre < (memAtual + 512) * Maquina.MB) {
            avisoEstado = "Sem espaço no celular para salvar o passo (precisa de uns "
                    + Escolha.humano((memAtual + 512) * Maquina.MB) + " livres).";
            return false;
        }
        String anterior = estado.passo();
        avisoEstado = "Passo terminado (" + Estado.nome(passo) + "): salvando, a máquina pausa alguns segundos...";
        try {
            // a mesma etiqueta não pode existir duas vezes (pode ter sobrado de antes): apaga se tiver
            tl.snapshot("snapshot-delete", Estado.tag(passo), 5 * 60_000);
            String erro = tl.snapshot("snapshot-save", Estado.tag(passo), 15 * 60_000);
            if (erro != null) {
                avisoEstado = "Não consegui salvar o passo (" + Estado.nome(passo) + "): " + erro;
                return false;
            }
            if (anterior != null && !anterior.equals(passo)) {
                tl.snapshot("snapshot-delete", Estado.tag(anterior), 5 * 60_000); // só o último fica
            }
            estado.registrar(chaveAtual, passo, disco);
            avisoEstado = "Passo salvo: " + Estado.nome(passo) + ". Se o app fechar, continua daqui.";
            return true;
        } catch (IOException e) {
            avisoEstado = "Não consegui salvar o passo: " + e.getMessage();
            return false;
        }
    }

    /**
     * Voltou de um passo salvo: acerta o relógio do Linux e troca de terminal e volta (chvt), para a
     * placa de vídeo desenhar a tela de novo (sem isso a virtio-gpu fica preta depois de voltar).
     */
    private void arrumarDepoisDeVoltar() {
        Process meu = processo;
        Thread t = new Thread(() -> {
            for (int i = 0; i < 12 && processo == meu; i++) {
                dormir(5000);
                if (tela == null || !tela.vivo) continue;
                try {
                    String r = Serie.executar("127.0.0.1", Maquina.PORTA_SERIE,
                            Serie.voltou(System.currentTimeMillis() / 1000), 3000);
                    if (r.contains("GSD-VOLTOU")) return;
                } catch (IOException e) {
                    // a serial ainda não respondeu
                }
            }
        }, "voltou");
        t.setDaemon(true);
        t.start();
    }

    /** Desligar pelo app: salva a máquina inteira ("hibernar") e só então sai. */
    private void hibernar(Process meu) {
        Tela tl = tela;
        if (tl == null || !tl.vivo || estado == null) return;
        if (salvarPasso(tl, "hibernar")) {
            hibernou = true;
            avisoEstado = "Máquina salva: da próxima vez ela continua daqui.";
            tl.sair();
            for (int i = 0; i < 60 && meu.isAlive(); i++) dormir(500);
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
     * Acompanha o boot, passo a passo: terminou um passo -> salva -> próximo.
     *   linux (o systemd/OpenRC apareceu) -> servicos (o login apareceu) -> area (a área de trabalho abriu)
     * Se o login apareceu e ninguém entrou, digita "gentoo"; se a área de trabalho não ligou em 2
     * minutos, digita pela serial os comandos que ligam.
     * @param salvo o passo de onde a máquina continuou (null = boot do zero)
     */
    private void acompanharBoot(String salvo) {
        Process meu = processo;
        int geracao = geracaoBoot;
        Thread t = new Thread(() -> {
            long loginEm = 0, comandosEm = 0;
            boolean usuarioVisto = false;
            int feito = salvo == null ? -1 : java.util.Arrays.asList(Estado.PASSOS).indexOf(salvo);
            while (processo == meu && rodando() && geracao == geracaoBoot && feito < 2) {
                dormir(3000);
                Tela tl = tela;
                if (tl == null || !tl.vivo) continue;
                boolean normal = vigia != null && "normal".equals(vigia.modo);
                String log = logDoBoot(64_000);
                if (loginEm == 0 && log.contains("login:")) loginEm = System.currentTimeMillis();
                long agora = System.currentTimeMillis();
                // passo 1: o Linux começou (o kernel e o initramfs já passaram)
                if (feito < 0 && (log.contains("Welcome to") || log.contains("OpenRC"))) {
                    salvarPasso(tl, "linux");
                    feito = 0;
                    continue;
                }
                // passo 2: os serviços ligaram (apareceu o login)
                if (feito < 1 && loginEm != 0) {
                    salvarPasso(tl, "servicos");
                    feito = 1;
                    continue;
                }
                // 10 s depois do login aparecer: se ninguém entrou na área de trabalho, escolhe o
                // usuário digitando "gentoo" + Enter na tela. Confere antes pela serial, porque com a
                // sessão já aberta o Enter cairia numa janela aberta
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
                // passo 3: a área de trabalho abriu (sem ela, uns minutos depois do login/comandos)
                if (!normal && (loginEm == 0 || agora - Math.max(loginEm + 60_000, comandosEm) < 300_000)) continue;
                if (normal) dormir(20_000); // a área de trabalho termina de abrir
                if (tl.placaAtiva && tl.preta()) continue; // não salva uma tela preta
                if (geracao != geracaoBoot || processo != meu) return;
                salvarPasso(tl, "area");
                feito = 2;
            }
        }, "passos-do-boot");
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
    private void vigiarTelaPreta(boolean restaurado) {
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
                    avisoEstado = "A tela continua preta depois de 2 reinícios. Tente \"Esquecer o estado salvo\""
                            + " ou mande um print.";
                    return;
                }
                reiniciosTelaPreta++;
                if (restaurado) estado.apagar(); // o passo salvo levou à tela preta: não serve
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
                acompanharBoot(null);
                vigiarTelaPreta(false);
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

    /** Desligar pelo app: salva a máquina ("hibernar") e sai; da próxima vez ela continua daqui. */
    public static void desligar() {
        Process p = processo;
        VmService s = instancia;
        if (p == null) return;
        if (s == null || desligando) {
            p.destroy();
            return;
        }
        desligando = true;
        Thread t = new Thread(() -> {
            try {
                s.hibernar(p);
            } finally {
                if (p.isAlive()) p.destroy();
                desligando = false;
            }
        }, "hibernar");
        t.start();
    }

    /** O Android fechou o serviço: sai na hora (sem tempo de salvar). */
    private static void matar() {
        Process p = processo;
        if (p != null) p.destroy();
    }

    @Override
    public void onDestroy() {
        matar();
        super.onDestroy();
    }
}
