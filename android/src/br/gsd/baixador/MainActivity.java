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
import android.text.TextUtils;
import android.view.View;
import android.widget.Button;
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
                    //noinspection ResultOfMethodCallIgnored
                    origem.delete(); // libera o espaço: a ISO agora está no destino
                    prefs.edit().remove("pronta").apply();
                    barra.setVisibility(View.GONE);
                    status.setText("ISO salva! Pode gravar no pendrive (Ventoy/Rufus) ou usar numa máquina virtual.");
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
}
