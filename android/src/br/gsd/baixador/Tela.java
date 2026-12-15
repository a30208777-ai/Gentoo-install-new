package br.gsd.baixador;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.LinkedBlockingQueue;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * A tela da máquina SEM VNC: o app pede ao QEMU um print da tela (QMP "screendump") num FIFO
 * (cano na memória, sem gravar arquivo a cada quadro), compara com o print anterior por blocos
 * e anota só o que mudou para cada página/TV conectada. Toque e teclado vão pelo próprio QMP
 * ("input-send-event"): teclas físicas (scancodes) e mouse absoluto (usb-tablet).
 */
final class Tela {

    static final int BLOCO = 32;              // tamanho do bloco da comparação
    static final long INTERVALO_RAPIDO_MS = 100;   // mudando: até ~10 prints por segundo
    static final long INTERVALO_LENTO_MS = 400;    // parado: menos prints (a página recebe o tique de 1 s)
    static final long INTERVALO_TECLA_MS = 20;     // a fila do teclado emulado é pequena

    final Object trava = new Object();
    int largura, altura;
    byte[] fb = new byte[0];  // R,G,B por pixel (o último print)
    long quadro;
    volatile boolean vivo;
    final boolean ext = true; // sempre teclas físicas
    int focoX, focoY;
    final Set<ClienteTela> clientes = new HashSet<>();

    private final Map<String, Teclado.Passo[]> mapa;
    private final File destino;      // FIFO (ou arquivo comum, se não der para criar FIFO)
    private final boolean fifo;
    private final LinkedBlockingQueue<Object> fila = new LinkedBlockingQueue<>();
    private final Object envio = new Object();
    private Socket sock;
    private BufferedReader in;
    private OutputStream out;
    private int botoes;              // botões do mouse apertados agora
    private volatile long ultimaEntrada; // mexeu agora há pouco: prints mais rápidos

    Tela(String layout, File destino, boolean fifo) {
        this.mapa = Teclado.mapa(layout);
        this.destino = destino;
        this.fifo = fifo;
    }

    // ---------- QMP ----------

    void conectar(String host, int porta, long esperaMs) throws IOException {
        long fim = System.currentTimeMillis() + esperaMs;
        while (true) {
            try {
                Socket s = new Socket();
                s.connect(new InetSocketAddress(host, porta), 5000);
                sock = s;
                break;
            } catch (IOException e) {
                if (System.currentTimeMillis() > fim) throw e;
                dormir(300);
            }
        }
        sock.setTcpNoDelay(true);
        in = new BufferedReader(new InputStreamReader(sock.getInputStream(), StandardCharsets.UTF_8));
        out = sock.getOutputStream();
        String ola = in.readLine();
        if (ola == null || !ola.contains("QMP")) throw new IOException("não é o QMP do QEMU");
        comando("{\"execute\":\"qmp_capabilities\"}");
        vivo = true;
        Thread t = new Thread(this::entradas, "entradas");
        t.setDaemon(true);
        t.start();
    }

    /** Manda um comando QMP e espera a resposta (pula os eventos que chegarem no meio). */
    JSONObject comando(String json) throws IOException {
        synchronized (envio) {
            out.write((json + "\n").getBytes(StandardCharsets.UTF_8));
            out.flush();
            while (true) {
                String linha = in.readLine();
                if (linha == null) throw new IOException("o QEMU fechou o QMP");
                try {
                    JSONObject r = new JSONObject(linha);
                    if (r.has("return")) return r;
                    if (r.has("error")) throw new IOException(r.getJSONObject("error").optString("desc", linha));
                } catch (JSONException e) {
                    throw new IOException("resposta QMP inválida: " + linha);
                }
            }
        }
    }

    // ---------- estado salvo (passo a passo) ----------

    /**
     * Roda um snapshot do QEMU no disco ("snapshot-save" ou "snapshot-delete"): a memória, o
     * processador e o disco do mesmo instante. A máquina pausa só enquanto grava e continua sozinha.
     * Devolve null se deu certo, ou o motivo do erro.
     */
    String snapshot(String acao, String tag, long limiteMs) throws IOException {
        String id = "gsd-" + System.nanoTime();
        String args = "\"job-id\":" + JSONObject.quote(id) + ",\"tag\":" + JSONObject.quote(tag)
                + ("snapshot-save".equals(acao) ? ",\"vmstate\":\"" + Maquina.NO_DISCO + "\"" : "")
                + ",\"devices\":[\"" + Maquina.NO_DISCO + "\"]";
        comando("{\"execute\":" + JSONObject.quote(acao) + ",\"arguments\":{" + args + "}}");
        long fim = System.currentTimeMillis() + limiteMs;
        while (true) {
            org.json.JSONArray jobs = comando("{\"execute\":\"query-jobs\"}").optJSONArray("return");
            JSONObject j = null;
            for (int i = 0; jobs != null && i < jobs.length(); i++) {
                if (id.equals(jobs.optJSONObject(i).optString("id"))) j = jobs.optJSONObject(i);
            }
            if (j == null) return "o QEMU perdeu o trabalho " + acao;
            if ("concluded".equals(j.optString("status"))) {
                String erro = j.optString("error", "");
                try {
                    comando("{\"execute\":\"job-dismiss\",\"arguments\":{\"id\":" + JSONObject.quote(id) + "}}");
                } catch (IOException e) {
                    // já foi
                }
                return erro.isEmpty() ? null : erro;
            }
            if (System.currentTimeMillis() > fim) return "demorou demais";
            dormir(300);
        }
    }

    /** Desliga o QEMU (depois de hibernar). */
    void sair() {
        try {
            comando("{\"execute\":\"quit\"}");
        } catch (IOException e) {
            // ele já saiu
        }
    }

    // ---------- prints ----------

    /** A virtio-gpu (Maquina.PLACA) existe nesta máquina: o print vem dela quando estiver ativa. */
    volatile boolean temPlaca;
    /** O último print veio da virtio-gpu (o Linux já está usando a placa de verdade). */
    volatile boolean placaAtiva;

    /** Print da tela que está ligada: a virtio-gpu quando o Linux já a usa, senão a ramfb
     *  (firmware, GRUB e o começo do boot). */
    byte[][] print() throws IOException {
        if (temPlaca) {
            byte[][] p = print(Maquina.PLACA);
            if (p != null) {
                int w = (p[0][0] & 0xFF) << 8 | p[0][1] & 0xFF, h = (p[0][2] & 0xFF) << 8 | p[0][3] & 0xFF;
                if (!inativa(w, h, p[1])) {
                    placaAtiva = true;
                    return p;
                }
            }
        }
        placaAtiva = false;
        return print(null);
    }

    /** A tela que o QEMU mostra quando a placa ainda não está ligada: fundo preto e só a frase
     *  "Display output is not active." no meio, numa cor só. */
    static boolean inativa(int w, int h, byte[] rgb) {
        int cor = -1, achou = 0, meio = h / 2;
        for (int y = 0; y < h; y++) {
            int linha = y * w * 3;
            for (int x = 0; x < w; x++) {
                int i = linha + x * 3;
                int c = (rgb[i] & 0xFF) << 16 | (rgb[i + 1] & 0xFF) << 8 | rgb[i + 2] & 0xFF;
                if (c == 0) continue;
                if (Math.abs(y - meio) > 24) return false;
                if (cor == -1) cor = c;
                else if (c != cor) return false;
                achou++;
            }
        }
        return achou > 0;
    }

    /** Quando a pessoa mexeu pela última vez (toque/teclado). */
    long ultimaEntrada() {
        return ultimaEntrada;
    }

    /** O último print está todo preto (ou quase): a área de trabalho não apareceu. */
    boolean preta() {
        synchronized (trava) {
            if (fb.length == 0) return false;
            for (int i = 0; i + 2 < fb.length; i += 3 * 7) {
                if ((fb[i] & 0xFF) > 16 || (fb[i + 1] & 0xFF) > 16 || (fb[i + 2] & 0xFF) > 16) return false;
            }
            return true;
        }
    }

    /** Reinicia a máquina (como o botão reset): volta pelo firmware, GRUB e boot. */
    void reiniciar() throws IOException {
        comando("{\"execute\":\"system_reset\"}");
    }

    /** Tira um print da tela (PPM: "P6 largura altura 255" + RGB) de uma placa (null = a primeira).
     *  Devolve null se o QEMU não tem essa placa. */
    byte[][] print(String placa) throws IOException {
        final byte[][] lido = new byte[1][];
        final IOException[] erro = new IOException[1];
        Thread leitor = null;
        if (fifo) { // o leitor abre o cano antes; o QEMU escreve e fecha
            leitor = new Thread(() -> {
                try (InputStream f = new FileInputStream(destino)) {
                    lido[0] = ServidorBytes.ler(f);
                } catch (IOException e) {
                    erro[0] = e;
                }
            }, "le-print");
            leitor.setDaemon(true);
            leitor.start();
        }
        try {
            comando("{\"execute\":\"screendump\",\"arguments\":{\"filename\":" + JSONObject.quote(destino.getPath())
                    + (placa == null ? "" : ",\"device\":" + JSONObject.quote(placa)) + "}}");
        } catch (IOException e) {
            if (fifo && leitor != null) { // o QEMU não escreveu: solta o leitor do cano
                try (OutputStream o = new FileOutputStream(destino)) {
                    o.flush();
                } catch (IOException ignorado) {
                }
            }
            if (placa == null || sock == null || sock.isClosed()) throw e;
            temPlaca = false; // essa placa não existe neste QEMU: fica só na primeira
            return null;
        }
        if (fifo) {
            try {
                leitor.join(5000);
            } catch (InterruptedException e) {
                throw new IOException(e);
            }
            if (erro[0] != null) throw erro[0];
            if (lido[0] == null) throw new IOException("o print não chegou");
        } else {
            try (InputStream f = new FileInputStream(destino)) {
                lido[0] = ServidorBytes.ler(f);
            }
        }
        return ppm(lido[0]);
    }

    /** {cabeçalho[largura, altura], pixels RGB}. */
    static byte[][] ppm(byte[] d) throws IOException {
        int[] campos = new int[3];
        int i = 2, n = 0;
        if (d.length < 2 || d[0] != 'P' || d[1] != '6') throw new IOException("print não é PPM");
        while (n < 3) {
            while (i < d.length && (d[i] == ' ' || d[i] == '\n' || d[i] == '\r' || d[i] == '\t')) i++;
            if (i < d.length && d[i] == '#') {
                while (i < d.length && d[i] != '\n') i++;
                continue;
            }
            int v = 0;
            while (i < d.length && d[i] >= '0' && d[i] <= '9') v = v * 10 + (d[i++] - '0');
            campos[n++] = v;
        }
        i++; // um espaço depois do 255
        int w = campos[0], h = campos[1];
        if (d.length - i < w * h * 3) throw new IOException("print cortado");
        byte[] rgb = new byte[w * h * 3];
        System.arraycopy(d, i, rgb, 0, rgb.length);
        return new byte[][]{{(byte) (w >> 8), (byte) w, (byte) (h >> 8), (byte) h}, rgb};
    }

    /** Laço: tira prints, acha os blocos que mudaram e avisa as páginas. */
    void rodar() {
        try {
            while (vivo) {
                long t0 = System.currentTimeMillis();
                byte[][] p = print();
                int w = (p[0][0] & 0xFF) << 8 | p[0][1] & 0xFF, h = (p[0][2] & 0xFF) << 8 | p[0][3] & 0xFF;
                aplicar(w, h, p[1]);
                boolean ativo = System.currentTimeMillis() - ultimaEntrada < 3000;
                long falta = (ativo ? INTERVALO_RAPIDO_MS : INTERVALO_LENTO_MS) - (System.currentTimeMillis() - t0);
                if (falta > 0) dormir(falta);
            }
        } catch (IOException e) {
            // QEMU desligou
        } finally {
            vivo = false;
            synchronized (trava) {
                trava.notifyAll();
            }
        }
    }

    /** Compara o print novo com o anterior por blocos e anota o que mudou. */
    void aplicar(int w, int h, byte[] rgb) {
        List<int[]> mudou = new ArrayList<>();
        synchronized (trava) {
            if (w != largura || h != altura) {
                largura = w;
                altura = h;
                fb = rgb;
                for (ClienteTela c : clientes) c.tudo = true;
                quadro++;
                trava.notifyAll();
                return;
            }
            for (int by = 0; by < h; by += BLOCO) {
                int bh = Math.min(BLOCO, h - by);
                for (int bx = 0; bx < w; bx += BLOCO) {
                    int bw = Math.min(BLOCO, w - bx);
                    if (!igual(fb, rgb, w, bx, by, bw, bh)) mudou.add(new int[]{bx, by, bw, bh});
                }
            }
            if (mudou.isEmpty()) return;
            fb = rgb;
            quadro++;
            for (ClienteTela c : clientes) c.dano.addAll(juntarLinhas(mudou));
            trava.notifyAll();
        }
    }

    private static boolean igual(byte[] a, byte[] b, int w, int x, int y, int bw, int bh) {
        for (int r = 0; r < bh; r++) {
            int i = ((y + r) * w + x) * 3;
            for (int k = 0; k < bw * 3; k++) if (a[i + k] != b[i + k]) return false;
        }
        return true;
    }

    /** Junta blocos vizinhos da mesma faixa num retângulo só (menos mensagens). */
    static List<int[]> juntarLinhas(List<int[]> blocos) {
        List<int[]> r = new ArrayList<>();
        int[] atual = null;
        for (int[] b : blocos) {
            if (atual != null && atual[1] == b[1] && atual[3] == b[3] && atual[0] + atual[2] == b[0]) {
                atual[2] += b[2];
            } else {
                if (atual != null) r.add(atual);
                atual = b.clone();
            }
        }
        if (atual != null) r.add(atual);
        return r;
    }

    /** Pixels RGB de uma região (chamar com a trava). */
    byte[] recorte(int x, int y, int w, int h) {
        byte[] b = new byte[w * h * 3];
        for (int r = 0; r < h; r++) System.arraycopy(fb, ((y + r) * largura + x) * 3, b, r * w * 3, w * 3);
        return b;
    }

    // ---------- toque e teclado (QMP input-send-event) ----------

    private void entradas() {
        try {
            while (vivo) {
                Object item = fila.take();
                if (item instanceof Long) {
                    dormir((Long) item);
                    continue;
                }
                if (item instanceof Movimento) {
                    // vários movimentos seguidos (o dedo arrastando): só o último importa — sem fila
                    // atrasando o toque enquanto o QEMU tira o print da tela
                    while (fila.peek() instanceof Movimento) item = fila.poll();
                    item = ((Movimento) item).json;
                }
                JSONObject r = comando((String) item);
                if (r == null) break;
                if (((String) item).contains("\"key\"")) dormir(INTERVALO_TECLA_MS);
            }
        } catch (IOException | InterruptedException e) {
            // QEMU desligou
        }
    }

    private void mandar(JSONArray eventos) {
        ultimaEntrada = System.currentTimeMillis();
        fila.add("{\"execute\":\"input-send-event\",\"arguments\":{\"events\":" + eventos + "}}");
    }

    /** Um movimento do mouse sem botão: pode ser trocado pelo próximo se ainda estiver na fila. */
    static final class Movimento {
        final String json;

        Movimento(String json) {
            this.json = json;
        }
    }

    private void mover(JSONArray eventos) {
        ultimaEntrada = System.currentTimeMillis();
        fila.add(new Movimento("{\"execute\":\"input-send-event\",\"arguments\":{\"events\":" + eventos + "}}"));
    }

    void ponteiro(int x, int y, int novos) throws JSONException {
        x = Math.max(0, Math.min(Math.max(largura, 1) - 1, x));
        y = Math.max(0, Math.min(Math.max(altura, 1) - 1, y));
        focoX = x;
        focoY = y;
        JSONArray ev = new JSONArray();
        ev.put(new JSONObject().put("type", "abs").put("data", new JSONObject().put("axis", "x")
                .put("value", (int) ((long) x * 0x7FFF / Math.max(largura - 1, 1)))));
        ev.put(new JSONObject().put("type", "abs").put("data", new JSONObject().put("axis", "y")
                .put("value", (int) ((long) y * 0x7FFF / Math.max(altura - 1, 1)))));
        String[] nomes = {"left", "middle", "right", "wheel-up", "wheel-down"};
        for (int i = 0; i < nomes.length; i++) {
            int bit = 1 << i;
            if ((novos & bit) != (botoes & bit)) {
                ev.put(new JSONObject().put("type", "btn").put("data",
                        new JSONObject().put("down", (novos & bit) != 0).put("button", nomes[i])));
            }
        }
        boolean soMover = ev.length() == 2; // nenhum botão mudou
        botoes = novos;
        if (soMover) mover(ev);
        else mandar(ev);
    }

    void fisica(int code, boolean apertada) {
        try {
            mandar(new JSONArray().put(new JSONObject().put("type", "key").put("data", new JSONObject()
                    .put("down", apertada).put("key", new JSONObject().put("type", "number").put("data", code)))));
        } catch (JSONException ignorado) {
            // não acontece
        }
    }

    void nome(String k, boolean apertada) {
        Integer xt = Teclado.XT.get(k);
        Teclado.Passo[] p = mapa.get(k.toLowerCase(java.util.Locale.ROOT));
        if (xt != null) fisica(xt, apertada);
        else if (k.length() == 1 && p != null) fisica(p[p.length - 1].code, apertada);
    }

    void digitar(String ch) {
        if ("\n".equals(ch)) ch = "Enter";
        Integer xt = Teclado.XT.get(ch);
        Teclado.Passo[] passos = xt != null ? new Teclado.Passo[]{new Teclado.Passo(xt, false)} : mapa.get(ch);
        if (passos == null) return; // caractere que o teclado ABNT2 não tem
        for (Teclado.Passo p : passos) {
            if (p.shift) fisica(Teclado.XT.get("Shift"), true);
            fisica(p.code, true);
            fisica(p.code, false);
            if (p.shift) fisica(Teclado.XT.get("Shift"), false);
        }
    }

    /** Um evento da página (o mesmo formato do start.py). */
    void evento(JSONObject e) throws IOException, JSONException {
        switch (e.optString("t")) {
            case "ponteiro":
                ponteiro((int) e.getDouble("x"), (int) e.getDouble("y"), e.optInt("b", 0));
                break;
            case "tecla":
                if (e.has("d")) nome(e.getString("k"), e.getInt("d") != 0);
                else digitar(e.getString("k"));
                break;
            case "texto": {
                String v = e.getString("v");
                for (int i = 0; i < v.length(); ) {
                    int cp = v.codePointAt(i);
                    digitar(new String(Character.toChars(cp)));
                    i += Character.charCount(cp);
                }
                break;
            }
            case "atalho": {
                JSONArray ks = e.getJSONArray("k");
                for (int i = 0; i < ks.length(); i++) nome(ks.getString(i), true);
                fila.add((long) (e.optDouble("segurar", 0.4) * 1000));
                for (int i = ks.length() - 1; i >= 0; i--) nome(ks.getString(i), false);
                break;
            }
            default:
                break;
        }
    }

    private static void dormir(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException ignorado) {
            Thread.currentThread().interrupt();
        }
    }

    void fechar() {
        vivo = false;
        try {
            if (sock != null) sock.close();
        } catch (IOException ignorado) {
            // já fechado
        }
    }
}
