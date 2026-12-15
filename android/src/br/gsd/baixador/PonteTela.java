package br.gsd.baixador;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * Visualizador próprio do Gentoo Sob Demanda (sem VNC), o mesmo do start.py:
 * servidor só em 127.0.0.1 que entrega a página e, por WebSocket, empurra sem o site pedir
 * só as regiões da tela que mudaram (a do último toque primeiro), um "tique" a cada 1 s parado
 * (nunca 0 fps) e a tela inteira a cada 10 s. Toque e teclado voltam pelo mesmo WebSocket.
 * Abre no app (WebView) e no Chrome: http://127.0.0.1:8090/
 *
 * Duas versões da tela: a NORMAL vem do /opt/gsd dentro do Gentoo (print do X, com a placa de
 * vídeo de verdade ou a falsa), repassada em /g/...; a de RECUPERAÇÃO é o print do próprio QEMU
 * (Tela, pelo QMP). O Vigia troca na hora quando a normal cai e a página mostra o porquê.
 */
final class PonteTela {

    static final int PORTA = 8090;
    static final long TICK_MS = 1000;
    static final long INTEIRO_MS = 10_000;

    private final Tela tela;
    private final byte[] pagina;
    private final int porta;
    final Vigia vigia;            // null: sem versão normal (só o print do QEMU)
    private ServerSocket servidor;

    PonteTela(Tela tela, byte[] pagina, int porta) {
        this(tela, pagina, porta, null);
    }

    /** A serial da máquina (boot.log): a página mostra a tela de carregamento com ela. */
    volatile File serial;
    /** Aviso do app sobre o boot (ex.: "Continuando da inicialização salva"). */
    volatile java.util.concurrent.Callable<String> avisoBoot;

    /** Onde começa, no boot.log, o boot atual (depois de um reinício o log continua no mesmo arquivo). */
    volatile long inicioLog;
    /** Conta os boots desta máquina: muda quando ela reinicia, e a página mostra o carregamento de novo. */
    volatile int geracaoBoot;

    /** Começou um boot novo (reinício): o log dele começa no fim do arquivo de agora. */
    void novoBoot() {
        File f = serial;
        inicioLog = f != null ? f.length() : 0;
        geracaoBoot++;
    }

    String boot() {
        return boot(false);
    }

    /** {"ativo", "pronto", "geracao", "aviso", "log" (fim da serial deste boot)} para a tela de
     *  carregamento. leve = sem o log (a página só confere se a máquina reiniciou). */
    String boot(boolean leve) {
        File f = serial;
        String log = "";
        if (f != null && !leve) {
            try (java.io.RandomAccessFile r = new java.io.RandomAccessFile(f, "r")) {
                long ini = Math.max(Math.min(inicioLog, r.length()), r.length() - 48 * 1024);
                r.seek(ini);
                byte[] b = new byte[(int) (r.length() - ini)];
                r.readFully(b);
                log = new String(b, StandardCharsets.UTF_8);
            } catch (IOException ignorado) {
                // ainda não existe
            }
        }
        String aviso = "";
        try {
            if (avisoBoot != null) aviso = String.valueOf(avisoBoot.call());
        } catch (Exception ignorado) {
        }
        boolean pronto = vigia != null && "normal".equals(vigia.modo);
        return "{\"ativo\":" + (f != null) + ",\"pronto\":" + pronto + ",\"geracao\":" + geracaoBoot
                + ",\"aviso\":" + JSONObject.quote(aviso)
                + ",\"log\":" + JSONObject.quote(log) + "}";
    }

    PonteTela(Tela tela, byte[] pagina, int porta, Vigia vigia) {
        this.tela = tela;
        this.pagina = pagina;
        this.porta = porta;
        this.vigia = vigia;
    }

    static String url() {
        return "http://127.0.0.1:" + PORTA + "/";
    }

    synchronized void iniciar() throws IOException {
        if (servidor != null) return;
        servidor = new ServerSocket(porta, 16, InetAddress.getByName("127.0.0.1"));
        thread(this::aceitar, "ponte-tela");
    }

    synchronized void parar() {
        try {
            if (servidor != null) servidor.close();
        } catch (IOException ignorado) {
            // já fechado
        }
        servidor = null;
        synchronized (tela.trava) {
            for (ClienteTela c : tela.clientes) c.fechado = true;
            tela.trava.notifyAll();
        }
    }

    int portaReal() {
        ServerSocket s = servidor;
        return s == null ? -1 : s.getLocalPort();
    }

    private static void thread(Runnable r, String nome) {
        Thread t = new Thread(r, nome);
        t.setDaemon(true);
        t.start();
    }

    private void aceitar() {
        ServerSocket s = servidor;
        while (s != null && !s.isClosed()) {
            try {
                Socket c = s.accept();
                thread(() -> atender(c), "pedido-tela");
            } catch (IOException e) {
                return;
            }
        }
    }

    // ---------- HTTP ----------

    private static String linha(InputStream in) throws IOException {
        StringBuilder s = new StringBuilder();
        int b;
        while ((b = in.read()) != -1 && b != '\n') if (b != '\r') s.append((char) b);
        return b == -1 && s.length() == 0 ? null : s.toString();
    }

    private void atender(Socket c) {
        try {
            c.setTcpNoDelay(true);
            InputStream in = new BufferedInputStream(c.getInputStream());
            OutputStream out = c.getOutputStream();
            String pedido = linha(in);
            if (pedido == null) {
                c.close();
                return;
            }
            Map<String, String> cab = new HashMap<>();
            String h;
            while ((h = linha(in)) != null && !h.isEmpty()) {
                int i = h.indexOf(':');
                if (i > 0) cab.put(h.substring(0, i).trim().toLowerCase(java.util.Locale.ROOT), h.substring(i + 1).trim());
            }
            String[] p = pedido.split(" ");
            String metodo = p[0], caminho = p.length > 1 ? p[1] : "/";
            String consulta = "";
            int q = caminho.indexOf('?');
            if (q >= 0) {
                consulta = caminho.substring(q + 1);
                caminho = caminho.substring(0, q);
            }
            if (vigia != null && caminho.startsWith("/g/")) {
                repassar(c, in, out, metodo, p[1].substring(2), cab);
                return;
            }
            if ("GET".equals(metodo) && "/ws".equals(caminho)) {
                websocket(c, in, out, cab);
                return;
            }
            try {
                if ("GET".equals(metodo) && "/".equals(caminho)) {
                    responder(out, 200, "text/html; charset=utf-8", pagina, null);
                } else if ("GET".equals(metodo) && "/frame".equals(caminho)) {
                    quadroAntigo(out, consulta);
                } else if ("GET".equals(metodo) && "/estado".equals(caminho)) {
                    String j;
                    synchronized (tela.trava) {
                        j = "{\"quadro\":" + tela.quadro + ",\"largura\":" + tela.largura + ",\"altura\":"
                                + tela.altura + ",\"vivo\":" + tela.vivo;
                    }
                    j += (vigia != null ? "," + vigia.estadoJson(tela.placaAtiva) : "") + "}";
                    responder(out, 200, "application/json", j.getBytes(StandardCharsets.UTF_8), null);
                } else if ("GET".equals(metodo) && "/boot".equals(caminho)) {
                    responder(out, 200, "application/json",
                            boot(consulta != null && consulta.contains("leve")).getBytes(StandardCharsets.UTF_8), null);
                } else if ("GET".equals(metodo) && "/mouse".equals(caminho)) {
                    // onde está o mouse (o celular no modo controle conta; a TV desenha o cursor)
                    responder(out, 200, "application/json", mouse.getBytes(StandardCharsets.UTF_8), null);
                } else if ("POST".equals(metodo) && "/mouse".equals(caminho)) {
                    int n = Integer.parseInt(cab.getOrDefault("content-length", "0"));
                    byte[] corpo = new byte[Math.min(Math.max(n, 0), 4096)];
                    new DataInputStream(in).readFully(corpo);
                    guardarMouse(new String(corpo, StandardCharsets.UTF_8));
                    responder(out, 204, "text/plain", new byte[0], null);
                } else if ("POST".equals(metodo) && "/entrada".equals(caminho)) {
                    int n = Integer.parseInt(cab.getOrDefault("content-length", "0"));
                    byte[] corpo = new byte[n];
                    new DataInputStream(in).readFully(corpo);
                    eventos(new String(corpo, StandardCharsets.UTF_8));
                    responder(out, 204, "text/plain", new byte[0], null);
                } else {
                    responder(out, 404, "text/plain", "nao encontrado".getBytes(StandardCharsets.UTF_8), null);
                }
            } finally {
                c.close();
            }
        } catch (IOException | RuntimeException e) {
            try {
                c.close();
            } catch (IOException ignorado) {
                // já fechado
            }
        }
    }

    /** /g/... vai para o /opt dentro do Gentoo (HTTP e WebSocket), pela porta que o QEMU repassa. */
    private void repassar(Socket c, InputStream in, OutputStream out, String metodo, String caminho,
                          Map<String, String> cab) throws IOException {
        Socket alvo = new Socket();
        try {
            alvo.connect(new java.net.InetSocketAddress("127.0.0.1", vigia.porta), 5000);
        } catch (IOException e) {
            responder(out, 502, "text/plain", "o /opt nao responde".getBytes(StandardCharsets.UTF_8), null);
            c.close();
            alvo.close();
            return;
        }
        alvo.setTcpNoDelay(true);
        boolean upgrade = cab.getOrDefault("upgrade", "").toLowerCase(java.util.Locale.ROOT).contains("websocket");
        StringBuilder s = new StringBuilder(metodo).append(' ').append(caminho.isEmpty() ? "/" : caminho).append(" HTTP/1.1\r\n");
        for (Map.Entry<String, String> e : cab.entrySet()) {
            if (!e.getKey().equals("host") && !e.getKey().equals("connection")) {
                s.append(e.getKey()).append(": ").append(e.getValue()).append("\r\n");
            }
        }
        s.append("Host: 127.0.0.1:8090\r\nConnection: ").append(upgrade ? "Upgrade" : "close").append("\r\n\r\n");
        OutputStream ao = alvo.getOutputStream();
        ao.write(s.toString().getBytes(StandardCharsets.ISO_8859_1));
        ao.flush();
        Thread ida = new Thread(() -> copiar(in, ao, alvo), "repasse-ida"); // corpo do POST e mensagens do WebSocket
        ida.setDaemon(true);
        ida.start();
        copiar(alvo.getInputStream(), out, c);
        alvo.close();
        c.close();
    }

    private static void copiar(InputStream de, OutputStream para, Socket fechar) {
        byte[] b = new byte[1 << 16];
        try {
            int n;
            while ((n = de.read(b)) > 0) {
                para.write(b, 0, n);
                para.flush();
            }
        } catch (IOException e) {
            // um dos lados fechou
        } finally {
            try {
                fechar.shutdownOutput();
            } catch (IOException ignorado) {
                // já fechado
            }
        }
    }

    private volatile String mouse = "{\"n\":0}";
    private long mouseN;

    /** Guarda a posição do mouse (só números: nada do que chega é repassado como texto). */
    synchronized void guardarMouse(String json) {
        try {
            JSONObject o = new JSONObject(json);
            mouseN++;
            mouse = "{\"x\":" + o.getInt("x") + ",\"y\":" + o.getInt("y") + ",\"n\":" + mouseN + "}";
        } catch (JSONException e) {
            // inválido: ignora
        }
    }

    String mouse() {
        return mouse;
    }

    private void eventos(String json) {
        try {
            JSONArray a = new JSONArray(json);
            for (int i = 0; i < a.length(); i++) tela.evento(a.getJSONObject(i));
        } catch (JSONException | IOException e) {
            // evento inválido: ignora
        }
    }

    /** Modo antigo (se o WebSocket não passar): a página pede a tela inteira, quadro a quadro. */
    private void quadroAntigo(OutputStream out, String consulta) throws IOException {
        long depois = -1;
        for (String kv : consulta.split("&")) {
            if (kv.startsWith("depois=")) {
                try {
                    depois = Long.parseLong(kv.substring(7));
                } catch (NumberFormatException ignorado) {
                    // fica -1
                }
            }
        }
        byte[] png;
        long q;
        synchronized (tela.trava) {
            long fim = System.currentTimeMillis() + 10_000;
            while (tela.quadro <= depois && tela.vivo && System.currentTimeMillis() < fim) {
                try {
                    tela.trava.wait(Math.max(1, fim - System.currentTimeMillis()));
                } catch (InterruptedException e) {
                    break;
                }
            }
            if (!tela.vivo) {
                responder(out, 204, "text/plain", new byte[0], null);
                return;
            }
            q = tela.quadro;
            png = Png.codificar(tela.largura, tela.altura, tela.fb);
        }
        responder(out, 200, "image/png", png, "X-Quadro: " + q + "\r\n");
    }

    private static void responder(OutputStream out, int codigo, String tipo, byte[] dados, String extra) throws IOException {
        String status = codigo == 200 ? "OK" : codigo == 204 ? "No Content" : codigo == 404 ? "Not Found"
                : codigo == 502 ? "Bad Gateway" : "Erro";
        String c = "HTTP/1.1 " + codigo + " " + status + "\r\nContent-Type: " + tipo + "\r\nContent-Length: "
                + dados.length + "\r\nCache-Control: no-store\r\nConnection: close\r\n" + (extra == null ? "" : extra) + "\r\n";
        out.write(c.getBytes(StandardCharsets.ISO_8859_1));
        out.write(dados);
        out.flush();
    }

    // ---------- WebSocket ----------

    static String aceitarChave(String chave) {
        try {
            MessageDigest sha1 = MessageDigest.getInstance("SHA-1");
            byte[] d = sha1.digest((chave + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").getBytes(StandardCharsets.US_ASCII));
            return base64(d);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Base64 (java.util.Base64 só existe a partir do Android 8). */
    static String base64(byte[] b) {
        String t = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
        StringBuilder s = new StringBuilder();
        for (int i = 0; i < b.length; i += 3) {
            int n = (b[i] & 0xFF) << 16 | (i + 1 < b.length ? (b[i + 1] & 0xFF) << 8 : 0) | (i + 2 < b.length ? b[i + 2] & 0xFF : 0);
            s.append(t.charAt(n >> 18 & 63)).append(t.charAt(n >> 12 & 63));
            s.append(i + 1 < b.length ? t.charAt(n >> 6 & 63) : '=');
            s.append(i + 2 < b.length ? t.charAt(n & 63) : '=');
        }
        return s.toString();
    }

    static byte[] quadroWs(int opcode, byte[] dados) {
        int n = dados.length;
        ByteBuffer b;
        if (n < 126) {
            b = ByteBuffer.allocate(2 + n).put((byte) (0x80 | opcode)).put((byte) n);
        } else if (n < 65536) {
            b = ByteBuffer.allocate(4 + n).put((byte) (0x80 | opcode)).put((byte) 126).putShort((short) n);
        } else {
            b = ByteBuffer.allocate(10 + n).put((byte) (0x80 | opcode)).put((byte) 127).putLong(n);
        }
        return b.put(dados).array();
    }

    private void websocket(Socket c, InputStream in, OutputStream out, Map<String, String> cab) throws IOException {
        String chave = cab.get("sec-websocket-key");
        if (chave == null || !cab.getOrDefault("upgrade", "").toLowerCase(java.util.Locale.ROOT).contains("websocket")) {
            responder(out, 400, "text/plain", "precisa de WebSocket".getBytes(StandardCharsets.UTF_8), null);
            c.close();
            return;
        }
        out.write(("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n"
                + "Sec-WebSocket-Accept: " + aceitarChave(chave) + "\r\n\r\n").getBytes(StandardCharsets.ISO_8859_1));
        out.flush();
        ClienteTela cliente = new ClienteTela(tela, out);
        synchronized (tela.trava) {
            tela.clientes.add(cliente);
        }
        thread(cliente::empurrar, "empurrar-tela");
        DataInputStream d = new DataInputStream(in);
        try {
            while (!cliente.fechado) { // o que chega: toque/teclado (JSON)
                int b0 = d.readUnsignedByte(), b1 = d.readUnsignedByte();
                int opcode = b0 & 0x0F;
                long n = b1 & 0x7F;
                if (n == 126) n = d.readUnsignedShort();
                else if (n == 127) n = d.readLong();
                byte[] mascara = new byte[4];
                if ((b1 & 0x80) != 0) d.readFully(mascara);
                if (n > 1 << 20) break; // mensagem grande demais para ser entrada
                byte[] dados = new byte[(int) n];
                d.readFully(dados);
                for (int i = 0; i < dados.length; i++) dados[i] ^= mascara[i % 4];
                if (opcode == 0x8) break;
                if (opcode == 0x9) cliente.enviar(0xA, dados);
                else if (opcode == 0x1) eventos(new String(dados, StandardCharsets.UTF_8));
            }
        } catch (IOException e) {
            // a página fechou
        } finally {
            cliente.fechado = true;
            synchronized (tela.trava) {
                tela.clientes.remove(cliente);
                tela.trava.notifyAll();
            }
            c.close();
        }
    }

    // ---------- o que mandar ----------

    /**
     * Só as regiões que mudaram, a do foco primeiro. Muitos pedaços viram um retângulo só;
     * quase a tela inteira vira a tela inteira.
     */
    static List<int[]> planejar(List<int[]> dano, int largura, int altura, int fx, int fy) {
        List<int[]> rets = new ArrayList<>();
        LinkedHashSet<String> vistos = new LinkedHashSet<>();
        for (int[] r : dano) {
            int w = Math.min(r[2], largura - r[0]), h = Math.min(r[3], altura - r[1]);
            if (w > 0 && h > 0 && vistos.add(r[0] + "," + r[1] + "," + w + "," + h)) rets.add(new int[]{r[0], r[1], w, h});
        }
        if (rets.isEmpty()) return rets;
        if (rets.size() > 24) {
            int x0 = Integer.MAX_VALUE, y0 = Integer.MAX_VALUE, x1 = 0, y1 = 0;
            for (int[] r : rets) {
                x0 = Math.min(x0, r[0]);
                y0 = Math.min(y0, r[1]);
                x1 = Math.max(x1, r[0] + r[2]);
                y1 = Math.max(y1, r[1] + r[3]);
            }
            rets = new ArrayList<>(Collections.singletonList(new int[]{x0, y0, x1 - x0, y1 - y0}));
        }
        long area = 0;
        for (int[] r : rets) area += (long) r[2] * r[3];
        if (area > 0.6 * largura * altura) return new ArrayList<>(Collections.singletonList(new int[]{0, 0, largura, altura}));
        rets.sort((a, b) -> Long.compare(distancia(a, fx, fy), distancia(b, fx, fy)));
        return rets;
    }

    private static long distancia(int[] r, int fx, int fy) {
        long dx = Math.max(Math.max(r[0] - fx, 0), fx - (r[0] + r[2]));
        long dy = Math.max(Math.max(r[1] - fy, 0), fy - (r[1] + r[3]));
        return dx * dx + dy * dy;
    }

    static byte[] juntar(byte[] cab, byte[] dados) {
        ByteArrayOutputStream o = new ByteArrayOutputStream(cab.length + dados.length);
        o.write(cab, 0, cab.length);
        o.write(dados, 0, dados.length);
        return o.toByteArray();
    }
}
