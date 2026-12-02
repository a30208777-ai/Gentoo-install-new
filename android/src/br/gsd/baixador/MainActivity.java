package br.gsd.baixador;

import android.app.Activity;
import android.app.ActivityManager;
import android.app.AlertDialog;
import android.app.DownloadManager;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.os.StatFs;
import android.text.InputType;
import android.text.TextUtils;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.channels.FileChannel;
import java.security.MessageDigest;
import java.util.List;
import java.util.Locale;

/** Baixador GSD: baixa a ISO do Gentoo Sob Demanda certa para este celular. */
public class MainActivity extends Activity {

    static final String INDICE =
            "https://github.com/a30208777-ai/Gentoo-install-new/releases/latest/download/gsd-isos.json";
    static final int PEDIDO_SALVAR = 1;

    private final Handler h = new Handler(Looper.getMainLooper());
    private SharedPreferences prefs;
    private DownloadManager dm;

    private TextView aparelho, resumo, status;
    private LinearLayout lista;
    private ProgressBar barra;
    private Button cancelar, salvar, atualizar;
    private boolean acompanhando;
    private TextView vmInfo, nuvemInfo;
    private ProgressBar barraNuvem;
    private Button ligar, verTela, desligarVm, enviarNuvem, baixarNuvem;
    private volatile boolean ocupadoNuvem;

    // ---------- tela ----------

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        prefs = getSharedPreferences("gsd", MODE_PRIVATE);
        dm = (DownloadManager) getSystemService(Context.DOWNLOAD_SERVICE);

        int m = dp(16);
        LinearLayout raiz = new LinearLayout(this);
        raiz.setOrientation(LinearLayout.VERTICAL);
        raiz.setPadding(m, m, m, m);

        TextView titulo = texto("Baixador do Gentoo Sob Demanda", 22);
        titulo.setTypeface(Typeface.DEFAULT_BOLD);
        raiz.addView(titulo);
        aparelho = texto("", 14);
        raiz.addView(aparelho);
        resumo = texto("Procurando as ISOs...", 16);
        resumo.setTypeface(Typeface.DEFAULT_BOLD);
        resumo.setPadding(0, m, 0, m / 2);
        raiz.addView(resumo);
        lista = new LinearLayout(this);
        lista.setOrientation(LinearLayout.VERTICAL);
        raiz.addView(lista);

        status = texto("", 14);
        status.setPadding(0, m, 0, 0);
        raiz.addView(status);
        barra = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        barra.setMax(1000);
        barra.setVisibility(View.GONE);
        raiz.addView(barra);

        cancelar = botao("Cancelar download", v -> cancelarDownload());
        salvar = botao("Salvar a ISO em... (pendrive, Downloads)", v -> escolherDestino());
        atualizar = botao("Verificar de novo", v -> carregarIndice());
        raiz.addView(cancelar);
        raiz.addView(salvar);
        raiz.addView(atualizar);

        TextView tVm = texto("Máquina virtual (usa a RAM e a CPU deste celular)", 18);
        tVm.setTypeface(Typeface.DEFAULT_BOLD);
        tVm.setPadding(0, m * 2, 0, m / 2);
        raiz.addView(tVm);
        vmInfo = texto("", 14);
        raiz.addView(vmInfo);
        ligar = botao("Ligar o Gentoo", v -> ligarVm());
        verTela = botao("Ver a tela do Gentoo", v -> startActivity(new Intent(this, VmActivity.class)));
        desligarVm = botao("Desligar a máquina virtual", v -> {
            VmService.desligar();
            h.postDelayed(this::atualizarVm, 1500);
        });
        raiz.addView(ligar);
        raiz.addView(verTela);
        raiz.addView(desligarVm);

        TextView tN = texto("Nuvem (seu disco virtual, uma pasta só sua)", 18);
        tN.setTypeface(Typeface.DEFAULT_BOLD);
        tN.setPadding(0, m * 2, 0, m / 2);
        raiz.addView(tN);
        nuvemInfo = texto("", 14);
        raiz.addView(nuvemInfo);
        barraNuvem = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        barraNuvem.setMax(1000);
        barraNuvem.setVisibility(View.GONE);
        raiz.addView(barraNuvem);
        raiz.addView(botao("Conta da nuvem (servidor, usuário e token)", v -> configurarNuvem()));
        enviarNuvem = botao("Enviar o disco para a nuvem", v -> enviarDisco(false));
        baixarNuvem = botao("Baixar o disco da nuvem", v -> baixarDisco());
        raiz.addView(enviarNuvem);
        raiz.addView(baixarNuvem);

        ScrollView sv = new ScrollView(this);
        sv.addView(raiz);
        setContentView(sv);

        mostrarAparelho();
        carregarIndice();
        atualizarBotoes();
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (prefs.contains("ids")) acompanhar();
        atualizarVm();
    }

    @Override
    protected void onPause() {
        super.onPause();
        acompanhando = false;
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    private TextView texto(String s, int sp) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(sp);
        return t;
    }

    private Button botao(String s, View.OnClickListener l) {
        Button b = new Button(this);
        b.setText(s);
        b.setAllCaps(false);
        b.setOnClickListener(l);
        return b;
    }

    private void atualizarBotoes() {
        boolean baixando = prefs.contains("ids");
        boolean pronta = prefs.contains("pronta") && new File(prefs.getString("pronta", "")).exists();
        cancelar.setVisibility(baixando ? View.VISIBLE : View.GONE);
        salvar.setVisibility(pronta ? View.VISIBLE : View.GONE);
        barra.setVisibility(baixando ? View.VISIBLE : View.GONE);
        if (pronta && !baixando) {
            status.setText("ISO pronta e conferida: " + prefs.getString("pronta", ""));
        }
    }

    private void semEspaco(String detalhe) {
        new AlertDialog.Builder(this)
                .setTitle("SEM ESPAÇO")
                .setMessage(Escolha.textoSemEspaco(detalhe))
                .setPositiveButton("OK", null)
                .show();
    }

    private void erro(String s) {
        new AlertDialog.Builder(this).setTitle("Erro").setMessage(s).setPositiveButton("OK", null).show();
    }

    // ---------- aparelho e índice ----------

    private File pasta() {
        File d = getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS);
        if (d == null) d = new File(getFilesDir(), "Download");
        //noinspection ResultOfMethodCallIgnored
        d.mkdirs();
        return d;
    }

    private long livre() {
        return new StatFs(pasta().getPath()).getAvailableBytes();
    }

    private long ram() {
        ActivityManager am = (ActivityManager) getSystemService(Context.ACTIVITY_SERVICE);
        ActivityManager.MemoryInfo mi = new ActivityManager.MemoryInfo();
        am.getMemoryInfo(mi);
        return mi.totalMem;
    }

    private void mostrarAparelho() {
        aparelho.setText(String.format(Locale.ROOT,
                "Celular: %s %s\nProcessador: %s\nMemória: %s · Livre: %s",
                Build.MANUFACTURER, Build.MODEL, TextUtils.join(", ", Build.SUPPORTED_ABIS),
                Escolha.humano(ram()), Escolha.humano(livre())));
    }

    private void carregarIndice() {
        resumo.setText("Procurando as ISOs...");
        lista.removeAllViews();
        new Thread(() -> {
            try {
                String json = baixarTexto(INDICE);
                List<Escolha.Iso> isos = Escolha.lerIndice(json);
                Escolha.Resultado r = Escolha.escolher(Build.SUPPORTED_ABIS, livre(), ram(), isos);
                h.post(() -> mostrarResultado(r));
            } catch (Exception e) {
                h.post(() -> resumo.setText("Não consegui ler a lista de ISOs (" + e.getMessage()
                        + "). Confira a internet e toque em \"Verificar de novo\"."));
            }
        }).start();
    }

    private static String baixarTexto(String url) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(20000);
        c.setReadTimeout(30000);
        c.setInstanceFollowRedirects(true);
        try (InputStream in = c.getInputStream()) {
            if (c.getResponseCode() != 200) throw new IOException("HTTP " + c.getResponseCode());
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            return out.toString("UTF-8");
        } finally {
            c.disconnect();
        }
    }

    private void mostrarResultado(Escolha.Resultado r) {
        mostrarAparelho();
        resumo.setText(r.resumo);
        lista.removeAllViews();
        for (Escolha.Avaliacao a : r.avaliacoes) {
            boolean ehRec = a.iso == r.recomendada;
            TextView t = texto((ehRec ? "★ " : "") + a.iso.nome + " · " + Escolha.humano(a.iso.tamanho)
                    + (a.iso.boot.isEmpty() ? "" : " · boot " + a.iso.boot)
                    + "\n" + a.motivo
                    + (a.iso.descricao.isEmpty() ? "" : "\n" + a.iso.descricao), 14);
            t.setPadding(0, dp(12), 0, dp(4));
            lista.addView(t);
            Button b = botao(ehRec ? "Baixar (recomendada)" : "Baixar mesmo assim", v -> baixar(a.iso));
            b.setEnabled(!prefs.contains("ids"));
            lista.addView(b);
        }
        if (r.semEspaco) semEspaco(r.detalheEspaco);
    }

    // ---------- download (DownloadManager: continua mesmo com o app fechado) ----------

    private File arquivoParte(Escolha.Iso iso, int i) {
        return new File(pasta(), String.format(Locale.ROOT, "%s.part%03d", iso.nome, i + 1));
    }

    private void baixar(Escolha.Iso iso) {
        if (prefs.contains("ids")) return;
        long precisa = iso.espacoNecessario();
        long livre = livre();
        if (livre < precisa) {
            semEspaco("(precisa " + Escolha.humano(precisa) + ", livre " + Escolha.humano(livre) + ")");
            return;
        }
        apagarArquivos(iso);
        StringBuilder ids = new StringBuilder();
        for (int i = 0; i < iso.partes.size(); i++) {
            Escolha.Parte p = iso.partes.get(i);
            DownloadManager.Request req = new DownloadManager.Request(Uri.parse(p.url))
                    .setTitle(iso.nome + " (parte " + (i + 1) + " de " + iso.partes.size() + ")")
                    .setDescription("Gentoo Sob Demanda")
                    .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE)
                    .setDestinationInExternalFilesDir(this, Environment.DIRECTORY_DOWNLOADS,
                            arquivoParte(iso, i).getName());
            if (ids.length() > 0) ids.append(',');
            ids.append(dm.enqueue(req));
        }
        prefs.edit().putString("ids", ids.toString()).putString("iso", iso.paraJson()).remove("pronta").apply();
        status.setText("Baixando " + iso.nome + "...");
        atualizarBotoes();
        carregarIndice();
        acompanhar();
    }

    private long[] ids() {
        String[] s = prefs.getString("ids", "").split(",");
        long[] r = new long[s.length];
        for (int i = 0; i < s.length; i++) r[i] = Long.parseLong(s[i]);
        return r;
    }

    private Escolha.Iso isoAtual() {
        try {
            return Escolha.Iso.deJson(prefs.getString("iso", ""));
        } catch (Exception e) {
            return null;
        }
    }

    private void acompanhar() {
        if (acompanhando) return;
        acompanhando = true;
        h.post(new Runnable() {
            @Override
            public void run() {
                if (!acompanhando || !prefs.contains("ids")) {
                    acompanhando = false;
                    return;
                }
                if (verificarDownload()) h.postDelayed(this, 1000);
                else acompanhando = false;
            }
        });
    }

    /** @return true se ainda está baixando. */
    private boolean verificarDownload() {
        Escolha.Iso iso = isoAtual();
        if (iso == null) {
            prefs.edit().remove("ids").remove("iso").apply();
            atualizarBotoes();
            return false;
        }
        long[] ids = ids();
        long feito = 0;
        int prontas = 0;
        try (Cursor c = dm.query(new DownloadManager.Query().setFilterById(ids))) {
            if (c == null || c.getCount() < ids.length) {
                falhou("O download foi cancelado fora do app.");
                return false;
            }
            while (c.moveToNext()) {
                int st = c.getInt(c.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS));
                long b = c.getLong(c.getColumnIndexOrThrow(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR));
                feito += Math.max(0, b);
                if (st == DownloadManager.STATUS_SUCCESSFUL) prontas++;
                if (st == DownloadManager.STATUS_FAILED) {
                    int motivo = c.getInt(c.getColumnIndexOrThrow(DownloadManager.COLUMN_REASON));
                    if (motivo == DownloadManager.ERROR_INSUFFICIENT_SPACE) {
                        falhou(null);
                        semEspaco("(o espaço acabou durante o download de " + iso.nome + ")");
                    } else {
                        falhou("Falha no download (código " + motivo + "). Tente de novo.");
                    }
                    return false;
                }
            }
        }
        barra.setProgress((int) (1000 * feito / Math.max(1, iso.tamanho)));
        status.setText(String.format(Locale.ROOT, "Baixando %s: %s de %s (%d de %d partes)",
                iso.nome, Escolha.humano(feito), Escolha.humano(iso.tamanho), prontas, ids.length));
        if (prontas == ids.length) {
            montar(iso);
            return false;
        }
        return true;
    }

    private void falhou(String msg) {
        Escolha.Iso iso = isoAtual();
        if (prefs.contains("ids")) dm.remove(ids());
        if (iso != null) apagarArquivos(iso);
        prefs.edit().remove("ids").remove("iso").apply();
        status.setText("");
        atualizarBotoes();
        carregarIndice();
        if (msg != null) erro(msg);
    }

    private void cancelarDownload() {
        falhou(null);
        status.setText("Download cancelado.");
    }

    private void apagarArquivos(Escolha.Iso iso) {
        for (int i = 0; i < iso.partes.size(); i++) {
            //noinspection ResultOfMethodCallIgnored
            arquivoParte(iso, i).delete();
        }
        //noinspection ResultOfMethodCallIgnored
        new File(pasta(), iso.nome).delete();
    }

    // ---------- juntar as partes e conferir o SHA-256 ----------

    private void montar(Escolha.Iso iso) {
        barra.setVisibility(View.VISIBLE);
        status.setText("Juntando as partes...");
        new Thread(() -> {
            File destino = new File(pasta(), iso.nome);
            try {
                //noinspection ResultOfMethodCallIgnored
                destino.delete();
                if (!arquivoParte(iso, 0).renameTo(destino)) throw new IOException("não consegui renomear a parte 1");
                for (int i = 1; i < iso.partes.size(); i++) {
                    File p = arquivoParte(iso, i);
                    try (FileChannel in = new FileInputStream(p).getChannel();
                         FileChannel out = new FileOutputStream(destino, true).getChannel()) {
                        long pos = 0, n = in.size();
                        while (pos < n) pos += in.transferTo(pos, n - pos, out);
                    }
                    //noinspection ResultOfMethodCallIgnored
                    p.delete();
                }
                String sha = sha256(destino);
                h.post(() -> {
                    dm.remove(ids());
                    prefs.edit().remove("ids").remove("iso").apply();
                    if (sha.equals(iso.sha256)) {
                        prefs.edit().putString("pronta", destino.getPath()).apply();
                        status.setText("Pronto! ISO baixada e conferida (SHA-256 bateu).");
                    } else {
                        //noinspection ResultOfMethodCallIgnored
                        destino.delete();
                        erro("A ISO baixada veio corrompida (SHA-256 diferente). Baixe de novo.");
                    }
                    atualizarBotoes();
                    carregarIndice();
                });
            } catch (IOException e) {
                h.post(() -> {
                    String m = String.valueOf(e.getMessage());
                    boolean cheio = m.contains("ENOSPC") || m.contains("No space");
                    falhou(cheio ? null : "Erro ao juntar as partes: " + m);
                    if (cheio) semEspaco("(o espaço acabou ao juntar as partes de " + iso.nome + ")");
                });
            }
        }).start();
    }

    private String sha256(File f) throws IOException {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            long total = f.length(), lido = 0;
            int ultimo = -1;
            byte[] buf = new byte[1 << 20];
            try (InputStream in = new FileInputStream(f)) {
                int n;
                while ((n = in.read(buf)) > 0) {
                    md.update(buf, 0, n);
                    lido += n;
                    int pct = (int) (100 * lido / Math.max(1, total));
                    if (pct != ultimo) {
                        ultimo = pct;
                        h.post(() -> {
                            status.setText("Conferindo o SHA-256... " + pct + "%");
                            barra.setProgress(pct * 10);
                        });
                    }
                }
            }
            StringBuilder s = new StringBuilder();
            for (byte x : md.digest()) s.append(String.format(Locale.ROOT, "%02x", x));
            return s.toString();
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IOException(e);
        }
    }

    // ---------- salvar onde o usuário quiser (pendrive OTG, Downloads...) ----------

    private void escolherDestino() {
        File f = new File(prefs.getString("pronta", ""));
        Intent i = new Intent(Intent.ACTION_CREATE_DOCUMENT)
                .addCategory(Intent.CATEGORY_OPENABLE)
                .setType("application/octet-stream")
                .putExtra(Intent.EXTRA_TITLE, f.getName());
        startActivityForResult(i, PEDIDO_SALVAR);
    }

    @Override
    protected void onActivityResult(int pedido, int resultado, Intent dados) {
        super.onActivityResult(pedido, resultado, dados);
        if (pedido != PEDIDO_SALVAR || resultado != RESULT_OK || dados == null || dados.getData() == null) return;
        Uri destino = dados.getData();
        File origem = new File(prefs.getString("pronta", ""));
        barra.setVisibility(View.VISIBLE);
        new Thread(() -> {
            try (InputStream in = new FileInputStream(origem);
                 OutputStream out = getContentResolver().openOutputStream(destino)) {
                if (out == null) throw new IOException("destino indisponível");
                byte[] buf = new byte[1 << 20];
                long total = origem.length(), feito = 0;
                int n;
                while ((n = in.read(buf)) > 0) {
                    out.write(buf, 0, n);
                    feito += n;
                    final int pct = (int) (100 * feito / Math.max(1, total));
                    if (feito % (64L << 20) < n) {
                        h.post(() -> {
                            status.setText("Salvando... " + pct + "%");
                            barra.setProgress(pct * 10);
                        });
                    }
                }
                out.flush();
                h.post(() -> {
                    // a cópia do app continua: é dela que a máquina virtual dá boot
                    barra.setVisibility(View.GONE);
                    status.setText("ISO salva! Pode gravar no pendrive (Ventoy/Rufus). A cópia do app fica para a máquina virtual.");
                    atualizarBotoes();
                });
            } catch (IOException e) {
                h.post(() -> {
                    barra.setVisibility(View.GONE);
                    String m = String.valueOf(e.getMessage());
                    if (m.contains("ENOSPC") || m.contains("No space")) {
                        semEspaco("(não coube no destino escolhido)");
                    } else {
                        erro("Não consegui salvar: " + m);
                    }
                    atualizarBotoes();
                });
            }
        }).start();
    }

    // ---------- máquina virtual (QEMU dentro do APK) ----------

    private boolean celularArm64() {
        for (String abi : Build.SUPPORTED_ABIS) if ("arm64-v8a".equals(abi)) return true;
        return false;
    }

    /** A ISO que a máquina virtual usa: a arm64 baixada pelo app (o QEMU do APK é arm64). */
    private File isoVm() {
        File f = new File(pasta(), "gsd-arm64.iso");
        return f.exists() && !prefs.contains("ids") ? f : null;
    }

    private void atualizarVm() {
        if (vmInfo == null) return;
        boolean rodando = VmService.rodando();
        File disco = VmService.disco(this);
        long mem = Maquina.memoriaMb(ram());
        int cpus = Maquina.nucleos(Runtime.getRuntime().availableProcessors());
        StringBuilder t = new StringBuilder();
        if (!celularArm64()) {
            t.append("Este celular não é ARM64: a máquina virtual do app não roda nele.");
        } else {
            t.append(rodando ? "● Ligada" : "○ Desligada")
                    .append(String.format(Locale.ROOT, " · %d MB de memória · %d núcleo(s)", mem, cpus));
            t.append("\nISO: ").append(isoVm() != null ? "gsd-arm64.iso" : "baixe a gsd-arm64.iso acima");
            t.append("\nDisco: ").append(disco.exists() ? Escolha.humano(disco.length()) + " usados" : "ainda não criado");
        }
        vmInfo.setText(t);
        ligar.setVisibility(rodando ? View.GONE : View.VISIBLE);
        ligar.setEnabled(celularArm64());
        verTela.setVisibility(rodando ? View.VISIBLE : View.GONE);
        desligarVm.setVisibility(rodando ? View.VISIBLE : View.GONE);
        enviarNuvem.setEnabled(!rodando && !ocupadoNuvem && disco.exists());
        baixarNuvem.setEnabled(!rodando && !ocupadoNuvem);
        String servidor = prefs.getString("nuvem_url", "");
        nuvemInfo.setText(servidor.isEmpty() ? "Configure a conta da nuvem para guardar o seu disco."
                : "Conta: " + prefs.getString("nuvem_usuario", "?") + " em " + servidor
                + (rodando ? "\nDesligue a máquina virtual para enviar ou baixar o disco." : ""));
    }

    private void ligarVm() {
        if (VmService.rodando()) {
            startActivity(new Intent(this, VmActivity.class));
            return;
        }
        File iso = isoVm();
        File disco = VmService.disco(this);
        if (iso == null && !disco.exists()) {
            erro("Baixe primeiro a ISO gsd-arm64.iso (lá em cima) para instalar o Gentoo no disco virtual.");
            return;
        }
        long livre = new StatFs(VmService.pastaVm(this).getPath()).getAvailableBytes();
        if (livre < 2L * 1024 * 1024 * 1024) {
            semEspaco("(o disco virtual precisa de pelo menos 2.0 GB livres no celular, livre "
                    + Escolha.humano(livre) + ")");
            return;
        }
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission("android.permission.POST_NOTIFICATIONS") != 0) {
            requestPermissions(new String[]{"android.permission.POST_NOTIFICATIONS"}, 2);
        }
        Intent i = new Intent(this, VmService.class)
                .putExtra(VmService.EXTRA_MEM, Maquina.memoriaMb(ram()))
                .putExtra(VmService.EXTRA_CPUS, Maquina.nucleos(Runtime.getRuntime().availableProcessors()));
        if (iso != null) i.putExtra(VmService.EXTRA_ISO, iso.getPath());
        if (Build.VERSION.SDK_INT >= 26) startForegroundService(i);
        else startService(i);
        startActivity(new Intent(this, VmActivity.class));
    }

    // ---------- nuvem (API gsd-nuvem no Render -> Supabase) ----------

    private void configurarNuvem() {
        LinearLayout l = new LinearLayout(this);
        l.setOrientation(LinearLayout.VERTICAL);
        l.setPadding(dp(16), dp(8), dp(16), 0);
        EditText url = new EditText(this);
        url.setHint("Servidor");
        url.setText(prefs.getString("nuvem_url", "https://gsd-nuvem.onrender.com"));
        EditText usuario = new EditText(this);
        usuario.setHint("Usuário (como no GSD_TOKENS do Render)");
        usuario.setText(prefs.getString("nuvem_usuario", ""));
        EditText token = new EditText(this);
        token.setHint("Token");
        token.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        token.setText(prefs.getString("nuvem_token", ""));
        l.addView(url);
        l.addView(usuario);
        l.addView(token);
        new AlertDialog.Builder(this)
                .setTitle("Conta da nuvem")
                .setView(l)
                .setPositiveButton("Salvar", (d, w) -> {
                    prefs.edit().putString("nuvem_url", url.getText().toString().trim())
                            .putString("nuvem_usuario", usuario.getText().toString().trim())
                            .putString("nuvem_token", token.getText().toString().trim()).apply();
                    atualizarVm();
                    verNuvem();
                })
                .setNegativeButton("Cancelar", null)
                .show();
    }

    private NuvemCliente nuvem() {
        String url = prefs.getString("nuvem_url", "");
        String token = prefs.getString("nuvem_token", "");
        if (url.isEmpty() || token.isEmpty()) {
            configurarNuvem();
            return null;
        }
        return new NuvemCliente(url, token);
    }

    private void verNuvem() {
        NuvemCliente n = nuvem();
        if (n == null) return;
        nuvemInfo.setText("Conectando na nuvem (o servidor grátis pode levar ~1 min para acordar)...");
        new Thread(() -> {
            try {
                org.json.JSONObject e = n.estado();
                String t = e.optBoolean("existe")
                        ? "Disco na nuvem: " + Escolha.humano(e.getJSONObject("disco").getLong("tamanho"))
                        + " (versão " + e.getJSONObject("disco").getLong("versao") + ")"
                        : "Ainda não há disco seu na nuvem.";
                String livre = "Espaço livre na nuvem: " + Escolha.humano(e.optLong("livre"));
                h.post(() -> nuvemInfo.setText(t + "\n" + livre));
            } catch (Exception ex) {
                h.post(() -> nuvemInfo.setText("Nuvem: " + ex.getMessage()));
            }
        }).start();
    }

    private NuvemCliente.Progresso progressoNuvem() {
        final long[] ultimo = {0};
        return (fase, feito, total) -> {
            long agora = System.currentTimeMillis();
            if (agora - ultimo[0] < 300 && feito < total) return;
            ultimo[0] = agora;
            h.post(() -> {
                barraNuvem.setProgress((int) (1000 * feito / Math.max(1, total)));
                nuvemInfo.setText(fase + ": " + Escolha.humano(feito) + " de " + Escolha.humano(total));
            });
        };
    }

    private void comecarNuvem() {
        ocupadoNuvem = true;
        barraNuvem.setVisibility(View.VISIBLE);
        barraNuvem.setProgress(0);
        atualizarVm();
    }

    private void terminarNuvem(String msg) {
        ocupadoNuvem = false;
        barraNuvem.setVisibility(View.GONE);
        atualizarVm();
        if (msg != null) nuvemInfo.setText(msg);
    }

    private void enviarDisco(boolean substituir) {
        if (VmService.rodando()) {
            erro("Desligue a máquina virtual antes de enviar o disco (senão ele vai pela metade).");
            return;
        }
        NuvemCliente n = nuvem();
        if (n == null) return;
        File disco = VmService.disco(this);
        File envio = new File(getCacheDir(), "envio.qcow2");
        long livre = new StatFs(getCacheDir().getPath()).getAvailableBytes();
        if (livre < disco.length() + 256L * 1024 * 1024) {
            semEspaco("(para comprimir o disco precisa de " + Escolha.humano(disco.length())
                    + " livres no celular, livre " + Escolha.humano(livre) + ")");
            return;
        }
        comecarNuvem();
        nuvemInfo.setText("Comprimindo o disco...");
        new Thread(() -> {
            try {
                File libs = new File(getApplicationInfo().nativeLibraryDir);
                //noinspection ResultOfMethodCallIgnored
                envio.delete();
                VmService.executar(Maquina.comprimir(new File(libs, "libqemu_img.so"), disco, envio), libs);
                n.enviar(envio, NuvemCliente.PARTE_PADRAO, substituir, progressoNuvem());
                h.post(() -> terminarNuvem("Disco enviado para a nuvem (" + Escolha.humano(envio.length()) + ")."));
            } catch (NuvemCliente.SemEspaco e) {
                h.post(() -> {
                    terminarNuvem(null);
                    if (e.cabeSemOAntigo) {
                        new AlertDialog.Builder(this)
                                .setTitle("SEM ESPAÇO")
                                .setMessage(Escolha.textoSemEspaco(e.detalhe)
                                        + "\n\nCabe se apagar o disco antigo da nuvem. Apagar e enviar este?")
                                .setPositiveButton("Apagar e enviar", (d, w) -> enviarDisco(true))
                                .setNegativeButton("Cancelar", null)
                                .show();
                    } else {
                        semEspaco(e.detalhe);
                    }
                });
            } catch (Exception e) {
                h.post(() -> {
                    terminarNuvem(null);
                    erro("Não consegui enviar o disco: " + e.getMessage());
                });
            } finally {
                //noinspection ResultOfMethodCallIgnored
                envio.delete();
            }
        }).start();
    }

    private void baixarDisco() {
        if (VmService.rodando()) {
            erro("Desligue a máquina virtual antes de trocar o disco.");
            return;
        }
        NuvemCliente n = nuvem();
        if (n == null) return;
        new AlertDialog.Builder(this)
                .setTitle("Baixar o disco da nuvem")
                .setMessage("O disco virtual deste celular será trocado pelo da nuvem. Continuar?")
                .setPositiveButton("Baixar", (d, w) -> {
                    comecarNuvem();
                    nuvemInfo.setText("Conectando na nuvem...");
                    new Thread(() -> {
                        try {
                            long tam = n.estado().getJSONObject("disco").getLong("tamanho");
                            long livre = new StatFs(VmService.pastaVm(this).getPath()).getAvailableBytes();
                            if (livre < tam + 256L * 1024 * 1024) {
                                h.post(() -> {
                                    terminarNuvem(null);
                                    semEspaco("(o disco da nuvem tem " + Escolha.humano(tam)
                                            + ", livre no celular " + Escolha.humano(livre) + ")");
                                });
                                return;
                            }
                            n.baixar(VmService.disco(this), progressoNuvem());
                            h.post(() -> terminarNuvem("Disco da nuvem baixado e conferido (SHA-256)."));
                        } catch (Exception e) {
                            h.post(() -> {
                                terminarNuvem(null);
                                erro("Não consegui baixar o disco: " + e.getMessage());
                            });
                        }
                    }).start();
                })
                .setNegativeButton("Cancelar", null)
                .show();
    }
}
