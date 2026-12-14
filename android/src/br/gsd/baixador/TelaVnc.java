package br.gsd.baixador;

import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.ByteBuffer;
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
 * Cliente VNC (RFB) próprio do app — o mesmo que a classe Tela do start.py: guarda a tela do
 * QEMU, conta os quadros, anota o que mudou para cada tela conectada e manda toque e teclado.
 */
final class TelaVnc {

    /** O teclado emulado do QEMU tem fila pequena: as teclas saem num ritmo fixo. */
    static final long INTERVALO_TECLA_MS = 20;

    final Object trava = new Object();
    int largura, altura;
    byte[] fb = new byte[0];   // R,G,B,X por pixel
    long quadro;
    volatile boolean vivo;
    volatile boolean ext;      // o QEMU aceitou teclas físicas
    int focoX, focoY;          // último toque: essa região vai primeiro
    final Set<ClienteTela> clientes = new HashSet<>();

    private final Map<String, Teclado.Passo[]> mapa;
    private final LinkedBlockingQueue<Object> filaTeclas = new LinkedBlockingQueue<>();
    private final Object envio = new Object();
    private Socket sock;
    private DataInputStream in;
    private OutputStream out;

    TelaVnc(String layout) {
        mapa = Teclado.mapa(layout);
    }

    // ---------- conexão ----------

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
                try {
                    Thread.sleep(300);
                } catch (InterruptedException ie) {
                    throw new IOException(ie);
                }
            }
        }
        sock.setTcpNoDelay(true);
        in = new DataInputStream(new BufferedInputStream(sock.getInputStream(), 1 << 16));
        out = sock.getOutputStream();
        byte[] versao = ler(12);
        if (versao[0] != 'R' || versao[1] != 'F' || versao[2] != 'B') throw new IOException("não é um servidor VNC");
        out.write("RFB 003.008\n".getBytes(java.nio.charset.StandardCharsets.US_ASCII));
        int n = in.readUnsignedByte();
        if (n == 0) throw new IOException(new String(ler(in.readInt()), "UTF-8"));
        boolean semSenha = false;
        for (byte t : ler(n)) semSenha |= t == 1;
        if (!semSenha) throw new IOException("o VNC pede senha");
        out.write(1);
        if (in.readInt() != 0) throw new IOException("VNC recusou a conexão");
        out.write(1); // ClientInit: compartilhado
        int w = in.readUnsignedShort(), h = in.readUnsignedShort();
        ler(16);
        ler(in.readInt());
        redimensionar(w, h);
        // 32 bits, R no byte 0, G no 1, B no 2
        out.write(ByteBuffer.allocate(20).put((byte) 0).put(new byte[3]).put((byte) 32).put((byte) 24)
                .put((byte) 0).put((byte) 1).putShort((short) 255).putShort((short) 255).putShort((short) 255)
                .put((byte) 0).put((byte) 8).put((byte) 16).put(new byte[3]).array());
        // Raw, CopyRect, DesktopSize e QEMU Extended Key Event
        out.write(ByteBuffer.allocate(20).put((byte) 2).put((byte) 0).putShort((short) 4)
                .putInt(0).putInt(1).putInt(-223).putInt(-258).array());
        out.flush();
        vivo = true;
        Thread t = new Thread(this::teclas, "teclas");
        t.setDaemon(true);
        t.start();
        pedir(false);
    }

    private byte[] ler(int n) throws IOException {
        byte[] b = new byte[n];
        in.readFully(b);
        return b;
    }

    private void redimensionar(int w, int h) {
        synchronized (trava) {
            largura = w;
            altura = h;
            fb = new byte[w * h * 4];
            for (ClienteTela c : clientes) c.tudo = true;
        }
    }

    void pedir(boolean incremental) throws IOException {
        byte[] m = ByteBuffer.allocate(10).put((byte) 3).put((byte) (incremental ? 1 : 0)).putShort((short) 0)
                .putShort((short) 0).putShort((short) largura).putShort((short) altura).array();
        synchronized (envio) {
            out.write(m);
            out.flush();
        }
    }

    // ---------- recebendo quadros ----------

    /** Laço de leitura (bloqueia até a máquina fechar a tela). */
    void rodar() {
        try {
            while (true) {
                int tipo = in.readUnsignedByte();
                if (tipo == 0) {
                    atualizacao();
                    pedir(true);
                } else if (tipo == 1) {        // SetColourMapEntries
                    in.readUnsignedByte();
                    in.readUnsignedShort();
                    ler(in.readUnsignedShort() * 6);
                } else if (tipo == 2) {        // Bell
                    continue;
                } else if (tipo == 3) {        // ServerCutText
                    ler(3);
                    ler(in.readInt());
                } else {
                    throw new IOException("mensagem VNC desconhecida: " + tipo);
                }
            }
        } catch (IOException e) {
            vivo = false;
            synchronized (trava) {
                trava.notifyAll();
            }
        }
    }

    private void atualizacao() throws IOException {
        in.readUnsignedByte();
        int n = in.readUnsignedShort();
        List<int[]> mudou = new ArrayList<>();
        for (int k = 0; k < n; k++) {
            int x = in.readUnsignedShort(), y = in.readUnsignedShort();
            int w = in.readUnsignedShort(), h = in.readUnsignedShort();
            int enc = in.readInt();
            if (enc == 0) {                     // Raw
                byte[] dados = ler(w * h * 4);
                synchronized (trava) {
                    for (int r = 0; r < h; r++) {
                        System.arraycopy(dados, r * w * 4, fb, ((y + r) * largura + x) * 4, w * 4);
                    }
                }
                if (w > 0 && h > 0) mudou.add(new int[]{x, y, w, h});
            } else if (enc == 1) {              // CopyRect
                int sx = in.readUnsignedShort(), sy = in.readUnsignedShort();
                synchronized (trava) {
                    byte[] tmp = new byte[w * h * 4];
                    for (int r = 0; r < h; r++) {
                        System.arraycopy(fb, ((sy + r) * largura + sx) * 4, tmp, r * w * 4, w * 4);
                    }
                    for (int r = 0; r < h; r++) {
                        System.arraycopy(tmp, r * w * 4, fb, ((y + r) * largura + x) * 4, w * 4);
                    }
                }
                if (w > 0 && h > 0) mudou.add(new int[]{x, y, w, h});
            } else if (enc == -223) {           // DesktopSize
                redimensionar(w, h);
            } else if (enc == -258) {           // teclas físicas aceitas
                ext = true;
            } else {
                throw new IOException("codificação VNC inesperada: " + enc);
            }
        }
        synchronized (trava) {
            quadro++;
            for (ClienteTela c : clientes) c.dano.addAll(mudou);
            trava.notifyAll();
        }
    }

    /** Pixels de uma região (chamar com a trava). */
    byte[] recorte(int x, int y, int w, int h) {
        byte[] b = new byte[w * h * 4];
        for (int r = 0; r < h; r++) System.arraycopy(fb, ((y + r) * largura + x) * 4, b, r * w * 4, w * 4);
        return b;
    }

    // ---------- toque e teclado ----------

    void ponteiro(int x, int y, int botoes) throws IOException {
        x = Math.max(0, Math.min(largura - 1, x));
        y = Math.max(0, Math.min(altura - 1, y));
        focoX = x;
        focoY = y;
        byte[] m = ByteBuffer.allocate(6).put((byte) 5).put((byte) botoes).putShort((short) x).putShort((short) y).array();
        synchronized (envio) {
            out.write(m);
            out.flush();
        }
    }

    private void teclas() {
        try {
            while (vivo) {
                Object item = filaTeclas.take();
                if (item instanceof Long) {
                    Thread.sleep((Long) item);
                    continue;
                }
                synchronized (envio) {
                    out.write((byte[]) item);
                    out.flush();
                }
                Thread.sleep(INTERVALO_TECLA_MS);
            }
        } catch (IOException | InterruptedException e) {
            // tela fechada
        }
    }

    void tecla(int sym, boolean apertada) {
        filaTeclas.add(ByteBuffer.allocate(8).put((byte) 4).put((byte) (apertada ? 1 : 0)).putShort((short) 0)
                .putInt(sym).array());
    }

    void fisica(int code, boolean apertada, int sym) {
        filaTeclas.add(ByteBuffer.allocate(12).put((byte) 255).put((byte) 0).putShort((short) (apertada ? 1 : 0))
                .putInt(sym).putInt(code).array());
    }

    /** Uma tecla pelo nome (Control, Enter, "a"...), apertando ou soltando, sem Shift automático. */
    void nome(String k, boolean apertada) {
        Integer xt = Teclado.XT.get(k);
        Teclado.Passo[] p = mapa.get(k.toLowerCase(java.util.Locale.ROOT));
        if (ext && (xt != null || (k.length() == 1 && p != null))) {
            fisica(xt != null ? xt : p[p.length - 1].code, apertada, Teclado.keysymDe(k));
            return;
        }
        int sym = Teclado.keysymDe(k);
        if (sym != 0) tecla(sym, apertada);
    }

    /** Um caractere completo: aperta Shift / tecla morta quando o layout pede. */
    void digitar(String ch) {
        if ("\n".equals(ch)) ch = "Enter";
        Integer xt = Teclado.XT.get(ch);
        Teclado.Passo[] passos = xt != null ? new Teclado.Passo[]{new Teclado.Passo(xt, false)} : mapa.get(ch);
        int sym = Teclado.keysymDe(ch);
        if (ext && passos != null) {
            for (Teclado.Passo p : passos) {
                if (p.shift) fisica(Teclado.XT.get("Shift"), true, Teclado.KEYSYM.get("Shift"));
                fisica(p.code, true, sym);
                fisica(p.code, false, sym);
                if (p.shift) fisica(Teclado.XT.get("Shift"), false, Teclado.KEYSYM.get("Shift"));
            }
            return;
        }
        if (sym != 0) {
            tecla(sym, true);
            tecla(sym, false);
        }
    }

    /** Um evento da página (o mesmo formato do start.py). */
    void evento(JSONObject e) throws IOException, JSONException {
        String t = e.optString("t");
        switch (t) {
            case "ponteiro":
                ponteiro((int) e.getDouble("x"), (int) e.getDouble("y"), e.optInt("b", 0));
                break;
            case "tecla":
                if (e.has("d")) nome(e.getString("k"), e.getInt("d") != 0); // teclado físico
                else digitar(e.getString("k"));                             // teclado do Android / botões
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
                filaTeclas.add((long) (e.optDouble("segurar", 0.4) * 1000)); // segura, na fila
                for (int i = ks.length() - 1; i >= 0; i--) nome(ks.getString(i), false);
                break;
            }
            default:
                break;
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
