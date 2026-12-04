package br.gsd.baixador;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * Login no GitHub pelo "device flow" (o app mostra um código; a pessoa confirma no github.com)
 * e a API de Codespaces: acha, cria, liga e desliga o Codespace que roda a ISO.
 */
public final class GitHubCliente {

    public static final String DONO = "a30208777-ai";
    public static final String REPO = "Gentoo-install-new";
    /** Branch de onde o Codespace nasce (tem o .devcontainer e o start.py). */
    public static final String REF = "main";
    /** Porta do start.py dentro do Codespace. */
    public static final int PORTA = 8090;
    public static final String DEVCONTAINER = ".devcontainer/devcontainer.json";
    static final String ESCOPO = "codespace";

    private final String api;   // https://api.github.com
    private final String site;  // https://github.com
    private final String token;

    public GitHubCliente(String token) {
        this("https://api.github.com", "https://github.com", token);
    }

    GitHubCliente(String api, String site, String token) {
        this.api = api;
        this.site = site;
        this.token = token;
    }

    /** O navegador interno só abre páginas do GitHub, em https. */
    public static boolean urlPermitida(String url) {
        try {
            java.net.URI u = new java.net.URI(url);
            String host = u.getHost() == null ? "" : u.getHost();
            return "https".equals(u.getScheme()) && (host.equals("github.com") || host.endsWith(".github.com")
                    || host.endsWith(".app.github.dev") || host.endsWith(".githubusercontent.com"));
        } catch (java.net.URISyntaxException e) {
            return false;
        }
    }

    // ---------- HTTP ----------

    static final class Resposta {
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
                throw new IOException("resposta inválida do GitHub (HTTP " + codigo + ")");
            }
        }
    }

    private Resposta pedir(String metodo, String url, String corpo, String tipo, boolean autenticado)
            throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setRequestMethod(metodo);
        c.setConnectTimeout(30_000);
        c.setReadTimeout(60_000);
        c.setRequestProperty("Accept", url.startsWith(api) ? "application/vnd.github+json" : "application/json");
        c.setRequestProperty("X-GitHub-Api-Version", "2022-11-28");
        c.setRequestProperty("User-Agent", "Baixador-GSD");
        if (autenticado && token != null) c.setRequestProperty("Authorization", "Bearer " + token);
        if (corpo != null) {
            byte[] b = corpo.getBytes(StandardCharsets.UTF_8);
            c.setDoOutput(true);
            c.setRequestProperty("Content-Type", tipo);
            c.setFixedLengthStreamingMode(b.length);
            try (OutputStream o = c.getOutputStream()) {
                o.write(b);
            }
        } else if ("POST".equals(metodo)) {
            c.setDoOutput(true);
            c.setFixedLengthStreamingMode(0);
            c.getOutputStream().close();
        }
        int codigo = c.getResponseCode();
        InputStream in = codigo >= 400 ? c.getErrorStream() : c.getInputStream();
        String texto = "";
        if (in != null) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            in.close();
            texto = out.toString("UTF-8");
        }
        c.disconnect();
        if (codigo == 401 && autenticado) throw new IOException("o GitHub recusou o login (conecte de novo)");
        return new Resposta(codigo, texto);
    }

    private static IOException erro(String oque, Resposta r) {
        String msg = r.corpo;
        try {
            msg = new JSONObject(r.corpo).optString("message", r.corpo);
        } catch (JSONException ignorado) {
            // não é JSON
        }
        return new IOException(oque + " (HTTP " + r.codigo + "): " + msg);
    }

    private static String form(String... kv) throws IOException {
        StringBuilder s = new StringBuilder();
        for (int i = 0; i < kv.length; i += 2) {
            if (s.length() > 0) s.append('&');
            s.append(URLEncoder.encode(kv[i], "UTF-8")).append('=').append(URLEncoder.encode(kv[i + 1], "UTF-8"));
        }
        return s.toString();
    }

    // ---------- login (device flow) ----------

    public static final class Codigo {
        public final String dispositivo, usuario, url;
        public final int intervalo, expiraEm;

        Codigo(JSONObject o) throws JSONException {
            dispositivo = o.getString("device_code");
            usuario = o.getString("user_code");
            url = o.getString("verification_uri");
            intervalo = o.optInt("interval", 5);
            expiraEm = o.optInt("expires_in", 900);
        }
    }

    /** Passo 1: pede o código que a pessoa digita em github.com/login/device. */
    public Codigo pedirCodigo(String clientId) throws IOException {
        Resposta r = pedir("POST", site + "/login/device/code",
                form("client_id", clientId, "scope", ESCOPO), "application/x-www-form-urlencoded", false);
        if (r.codigo != 200) throw erro("o GitHub não deu o código", r);
        try {
            JSONObject o = r.json();
            if (o.has("error")) throw new IOException(o.optString("error_description", o.getString("error")));
            return new Codigo(o);
        } catch (JSONException e) {
            throw new IOException(e);
        }
    }

    /** Resultado de uma consulta do passo 2. */
    public static final class Token {
        public final String token;     // != null: conectado
        public final String pendente;  // "authorization_pending" / "slow_down": tente de novo
        public final int novoIntervalo;

        Token(String token, String pendente, int novoIntervalo) {
            this.token = token;
            this.pendente = pendente;
            this.novoIntervalo = novoIntervalo;
        }
    }

    /** Passo 2: pergunta se a pessoa já confirmou (chame a cada "intervalo" segundos). */
    public Token consultarToken(String clientId, Codigo c) throws IOException {
        Resposta r = pedir("POST", site + "/login/oauth/access_token",
                form("client_id", clientId, "device_code", c.dispositivo,
                        "grant_type", "urn:ietf:params:oauth:grant-type:device_code"),
                "application/x-www-form-urlencoded", false);
        try {
            JSONObject o = r.json();
            if (o.has("access_token")) return new Token(o.getString("access_token"), null, 0);
            String e = o.optString("error", "erro desconhecido");
            switch (e) {
                case "authorization_pending":
                    return new Token(null, e, c.intervalo);
                case "slow_down":
                    return new Token(null, e, o.optInt("interval", c.intervalo + 5));
                case "expired_token":
                    throw new IOException("o código expirou; toque em Conectar de novo");
                case "access_denied":
                    throw new IOException("você recusou o acesso no GitHub");
                default:
                    throw new IOException(o.optString("error_description", e));
            }
        } catch (JSONException e) {
            throw new IOException(e);
        }
    }

    public String usuario() throws IOException {
        Resposta r = pedir("GET", api + "/user", null, null, true);
        if (r.codigo != 200) throw erro("não consegui ver o seu usuário", r);
        try {
            return r.json().getString("login");
        } catch (JSONException e) {
            throw new IOException(e);
        }
    }

    // ---------- Codespaces ----------

    public static final class Codespace {
        public final String nome, estado, maquina, web, branch, devcontainer;
        /** Há arquivos alterados ou commits não enviados dentro do Codespace (perde se apagar). */
        public final boolean alteracoes;

        Codespace(JSONObject o) throws JSONException {
            nome = o.getString("name");
            JSONObject git = o.optJSONObject("git_status");
            branch = git == null ? "" : git.optString("ref", "");
            alteracoes = git != null && (git.optBoolean("has_uncommitted_changes") || git.optBoolean("has_unpushed_changes"));
            devcontainer = o.isNull("devcontainer_path") ? "" : o.optString("devcontainer_path", "");
            estado = o.optString("state", "?");
            JSONObject m = o.optJSONObject("machine");
            maquina = m == null ? "?" : m.optString("display_name", m.optString("name", "?"));
            web = o.optString("web_url", "");
        }

        /** Endereço da tela (porta encaminhada do start.py). */
        public String urlTela() {
            return "https://" + nome + "-" + PORTA + ".app.github.dev/";
        }

        public boolean disponivel() {
            return "Available".equals(estado);
        }

        /** Criado com o .devcontainer do projeto (instala o QEMU e liga a ISO toda vez que liga)? */
        public boolean configurado() {
            return DEVCONTAINER.equals(devcontainer);
        }
    }

    /** O Codespace do Gentoo Sob Demanda deste usuário (o mais recente do repositório na branch REF), ou null.
     *  Codespaces de outras branches são ignorados: lá não há o .devcontainer que liga a ISO. */
    public Codespace acharCodespace() throws IOException {
        Resposta r = pedir("GET", api + "/repos/" + DONO + "/" + REPO + "/codespaces?per_page=100", null, null, true);
        if (r.codigo == 404) return null;
        if (r.codigo != 200) throw erro("não consegui listar seus Codespaces", r);
        try {
            JSONArray lista = r.json().getJSONArray("codespaces");
            Codespace melhor = null;
            String data = "";
            for (int i = 0; i < lista.length(); i++) {
                JSONObject o = lista.getJSONObject(i);
                JSONObject git = o.optJSONObject("git_status");
                if (git == null || !REF.equals(git.optString("ref"))) continue;
                String quando = o.optString("created_at", "");
                if (melhor == null || quando.compareTo(data) > 0) {
                    melhor = new Codespace(o);
                    data = quando;
                }
            }
            return melhor;
        } catch (JSONException e) {
            throw new IOException(e);
        }
    }

    /** Cria o Codespace na branch do projeto (a máquina é o tamanho: basicLinux32gb = 2 núcleos). */
    public Codespace criarCodespace(String maquina) throws IOException {
        try {
            JSONObject corpo = new JSONObject().put("ref", REF).put("machine", maquina)
                    .put("devcontainer_path", DEVCONTAINER);
            Resposta r = pedir("POST", api + "/repos/" + DONO + "/" + REPO + "/codespaces",
                    corpo.toString(), "application/json", true);
            if (r.codigo != 201 && r.codigo != 202) throw erro("o GitHub não criou o Codespace", r);
            return new Codespace(r.json());
        } catch (JSONException e) {
            throw new IOException(e);
        }
    }

    public Codespace ver(String nome) throws IOException {
        Resposta r = pedir("GET", api + "/user/codespaces/" + nome, null, null, true);
        if (r.codigo != 200) throw erro("não consegui ver o Codespace", r);
        try {
            return new Codespace(r.json());
        } catch (JSONException e) {
            throw new IOException(e);
        }
    }

    public Codespace ligar(String nome) throws IOException {
        Resposta r = pedir("POST", api + "/user/codespaces/" + nome + "/start", null, null, true);
        if (r.codigo == 402) throw new IOException("acabou a cota grátis de Codespaces deste mês");
        if (r.codigo != 200 && r.codigo != 202 && r.codigo != 304 && r.codigo != 409) throw erro("não consegui ligar o Codespace", r);
        return ver(nome);
    }

    /** Apaga o Codespace (o disco do Gentoo que estava nele vai junto). */
    public void apagar(String nome) throws IOException {
        Resposta r = pedir("DELETE", api + "/user/codespaces/" + nome, null, null, true);
        if (r.codigo != 202 && r.codigo != 200 && r.codigo != 204 && r.codigo != 404) throw erro("não consegui apagar o Codespace", r);
    }

    public void desligar(String nome) throws IOException {
        Resposta r = pedir("POST", api + "/user/codespaces/" + nome + "/stop", null, null, true);
        if (r.codigo != 200 && r.codigo != 202 && r.codigo != 304) throw erro("não consegui desligar o Codespace", r);
    }
}
