package br.gsd.baixador;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Locale;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** Fala com a API gsd-nuvem (Render): envia e baixa o disco virtual do usuário, em partes. */
public final class NuvemCliente {

    public static final long PARTE_PADRAO = 45L * 1024 * 1024; // < 50 MB do Supabase grátis

    public interface Progresso {
        void em(String fase, long feito, long total);
    }

    /** A nuvem não tem espaço (tela SEM ESPAÇO). */
    public static final class SemEspaco extends IOException {
        public final String detalhe;
        public final boolean cabeSemOAntigo;

        SemEspaco(String detalhe, boolean cabeSemOAntigo) {
            super("sem espaço na nuvem " + detalhe);
            this.detalhe = detalhe;
            this.cabeSemOAntigo = cabeSemOAntigo;
        }
    }

    private final String base;
    private final String token;

    public NuvemCliente(String base, String token) {
        this.base = base.replaceAll("/+$", "");
        this.token = token;
    }

    // ---------- HTTP ----------

    private static final class Resposta {
        final int codigo;
        final String corpo;

        Resposta(int codigo, String corpo) {
            this.codigo = codigo;
            this.corpo = corpo;
        }

        JSONObject json() throws IOException {
            try {
                return new JSONObject(corpo);
            } catch (JSONException e) {
                throw new IOException("resposta inválida da nuvem (HTTP " + codigo + "): " + corpo);
            }
        }
    }

    private Resposta pedir(String metodo, String caminho, byte[] corpo, int len, String tipo) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(base + caminho).openConnection();
        c.setRequestMethod(metodo);
        c.setConnectTimeout(90_000); // o Render grátis demora ~1 min para acordar
        c.setReadTimeout(300_000);
        c.setRequestProperty("Authorization", "Bearer " + token);
        if (corpo != null) {
            c.setDoOutput(true);
            c.setRequestProperty("Content-Type", tipo);
            c.setFixedLengthStreamingMode(len);
            try (OutputStream o = c.getOutputStream()) {
                o.write(corpo, 0, len);
            }
        }
        int codigo = c.getResponseCode();
        InputStream in = codigo >= 400 ? c.getErrorStream() : c.getInputStream();
        String texto = in == null ? "" : ler(in);
        c.disconnect();
        if (codigo == 401) throw new IOException("token recusado pela nuvem (confira usuário e token)");
        return new Resposta(codigo, texto);
    }

    private Resposta json(String metodo, String caminho, JSONObject corpo) throws IOException {
        byte[] b = corpo.toString().getBytes(StandardCharsets.UTF_8);
        return pedir(metodo, caminho, b, b.length, "application/json");
    }

    private static String ler(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        in.close();
        return out.toString("UTF-8");
    }

    private static IOException erro(String oque, Resposta r) {
        String msg = r.corpo;
        try {
            msg = new JSONObject(r.corpo).optString("erro", r.corpo);
        } catch (JSONException ignorado) {
            // corpo não é JSON
        }
        return new IOException(oque + " (HTTP " + r.codigo + "): " + msg);
    }

    // ---------- API ----------

    /** {"existe":bool, "disco":{...}, "livre":bytes, "cota":bytes} */
    public JSONObject estado() throws IOException {
        Resposta r = pedir("GET", "/disco", null, 0, null);
        if (r.codigo != 200) throw erro("não consegui ver o disco na nuvem", r);
        return r.json();
    }

    public void enviar(File arquivo, long tamParte, boolean substituir, Progresso p) throws IOException {
        long tam = arquivo.length();
        int partes = (int) Math.max(1, (tam + tamParte - 1) / tamParte);
        String sha = sha256(arquivo, p);
        try {
            JSONObject novo = new JSONObject().put("tamanho", tam).put("partes", partes)
                    .put("sha256", sha).put("substituir", substituir);
            Resposta r = json("POST", "/disco/novo", novo);
            if (r.codigo == 507) {
                JSONObject e = r.json();
                throw new SemEspaco(e.optString("detalhe", ""), e.optBoolean("cabe_sem_o_antigo", false));
            }
            if (r.codigo != 200) throw erro("a nuvem recusou o disco", r);
            long versao = r.json().getLong("versao");

            byte[] buf = new byte[(int) Math.min(tamParte, Math.max(tam, 1))];
            long enviado = 0;
            try (InputStream in = new FileInputStream(arquivo)) {
                for (int n = 1; n <= partes; n++) {
                    int lido = 0, k;
                    while (lido < buf.length && (k = in.read(buf, lido, buf.length - lido)) > 0) lido += k;
                    Resposta rp = null;
                    for (int tentativa = 1; tentativa <= 3; tentativa++) {
                        try {
                            rp = pedir("PUT", "/disco/v" + versao + "/parte/" + n, buf, lido,
                                    "application/octet-stream");
                            if (rp.codigo < 500) break;
                        } catch (IOException e) {
                            if (tentativa == 3) throw e;
                        }
                    }
                    if (rp == null || rp.codigo != 200) throw erro("falhou ao enviar a parte " + n, rp);
                    enviado += lido;
                    if (p != null) p.em("Enviando", enviado, tam);
                }
            }
            Resposta fim = json("POST", "/disco/v" + versao + "/concluir",
                    new JSONObject().put("tamanho", tam).put("partes", partes).put("sha256", sha));
            if (fim.codigo != 200) throw erro("a nuvem não fechou o envio", fim);
        } catch (JSONException e) {
            throw new IOException(e);
        }
    }

    /** Baixa o disco da nuvem para {@code destino}, conferindo o SHA-256. */
    public void baixar(File destino, Progresso p) throws IOException {
        Resposta r = pedir("GET", "/disco/urls", null, 0, null);
        if (r.codigo == 404) throw new IOException("ainda não há disco seu na nuvem");
        if (r.codigo != 200) throw erro("não consegui pegar o disco", r);
        try {
            JSONObject j = r.json();
            JSONObject disco = j.getJSONObject("disco");
            JSONArray urls = j.getJSONArray("partes");
            long total = disco.getLong("tamanho"), feito = 0;
            File tmp = new File(destino.getPath() + ".baixando");
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            try (OutputStream out = new FileOutputStream(tmp)) {
                byte[] buf = new byte[1 << 20];
                for (int i = 0; i < urls.length(); i++) {
                    HttpURLConnection c = (HttpURLConnection) new URL(urls.getString(i)).openConnection();
                    c.setConnectTimeout(60_000);
                    c.setReadTimeout(300_000);
                    if (c.getResponseCode() != 200) throw new IOException("parte " + (i + 1) + ": HTTP " + c.getResponseCode());
                    try (InputStream in = c.getInputStream()) {
                        int n;
                        while ((n = in.read(buf)) > 0) {
                            out.write(buf, 0, n);
                            md.update(buf, 0, n);
                            feito += n;
                            if (p != null) p.em("Baixando", feito, total);
                        }
                    }
                    c.disconnect();
                }
            }
            if (!hex(md.digest()).equals(disco.getString("sha256"))) {
                //noinspection ResultOfMethodCallIgnored
                tmp.delete();
                throw new IOException("o disco baixado veio corrompido (SHA-256 diferente)");
            }
            //noinspection ResultOfMethodCallIgnored
            destino.delete();
            if (!tmp.renameTo(destino)) throw new IOException("não consegui trocar o disco");
        } catch (JSONException | NoSuchAlgorithmException e) {
            throw new IOException(e);
        }
    }

    public static String sha256(File f, Progresso p) throws IOException {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            long total = f.length(), feito = 0;
            byte[] buf = new byte[1 << 20];
            try (InputStream in = new FileInputStream(f)) {
                int n;
                while ((n = in.read(buf)) > 0) {
                    md.update(buf, 0, n);
                    feito += n;
                    if (p != null) p.em("Conferindo", feito, total);
                }
            }
            return hex(md.digest());
        } catch (NoSuchAlgorithmException e) {
            throw new IOException(e);
        }
    }

    static String hex(byte[] b) {
        StringBuilder s = new StringBuilder();
        for (byte x : b) s.append(String.format(Locale.ROOT, "%02x", x));
        return s.toString();
    }
}
