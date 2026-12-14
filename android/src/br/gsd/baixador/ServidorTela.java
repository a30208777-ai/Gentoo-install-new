package br.gsd.baixador;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Locale;

/**
 * Servidor web mínimo (só em 127.0.0.1) que entrega a página do noVNC para abrir a tela do
 * Gentoo no Chrome do próprio celular: http://127.0.0.1:8090/ . A página conecta direto no
 * websocket do QEMU (127.0.0.1:5700). Nada sai do aparelho.
 */
public final class ServidorTela {

    public static final int PORTA = 8090;

    /** De onde vêm os arquivos (no app: assets/novnc; nos testes: uma pasta). */
    public interface Fonte {
        InputStream abrir(String caminho) throws IOException;
    }

    private final Fonte fonte;
    private final int porta;
    private ServerSocket servidor;

    public ServidorTela(Fonte fonte, int porta) {
        this.fonte = fonte;
        this.porta = porta;
    }

    /** Endereço que o Chrome abre (redireciona para a página do noVNC já conectando). */
    public static String url(int porta) {
        return "http://127.0.0.1:" + porta + "/";
    }

    static String paginaInicial() {
        return String.format(Locale.ROOT,
                "/vnc.html?autoconnect=1&reconnect=1&reconnect_delay=2000&resize=scale&host=127.0.0.1&port=%d&path=",
                Maquina.PORTA_WEBSOCKET);
    }

    public synchronized void iniciar() throws IOException {
        if (servidor != null) return;
        servidor = new ServerSocket(porta, 16, InetAddress.getByName("127.0.0.1"));
        Thread t = new Thread(this::aceitar, "servidor-tela");
        t.setDaemon(true);
        t.start();
    }

    public synchronized void parar() {
        if (servidor == null) return;
        try {
            servidor.close();
        } catch (IOException ignorado) {
            // já fechado
        }
        servidor = null;
    }

    public int portaReal() {
        ServerSocket s = servidor;
        return s == null ? -1 : s.getLocalPort();
    }

    private void aceitar() {
        ServerSocket s = servidor;
        while (s != null && !s.isClosed()) {
            try {
                Socket c = s.accept();
                Thread t = new Thread(() -> atender(c), "pedido-tela");
                t.setDaemon(true);
                t.start();
            } catch (IOException e) {
                return; // servidor fechado
            }
        }
    }

    private void atender(Socket c) {
        try (Socket cliente = c) {
            cliente.setSoTimeout(15_000);
            BufferedReader in = new BufferedReader(new InputStreamReader(cliente.getInputStream(), StandardCharsets.ISO_8859_1));
            String linha = in.readLine();
            if (linha == null) return;
            String h;
            while ((h = in.readLine()) != null && !h.isEmpty()) {
                // ignora os cabeçalhos
            }
            String[] partes = linha.split(" ");
            OutputStream out = cliente.getOutputStream();
            if (partes.length < 2 || !(partes[0].equals("GET") || partes[0].equals("HEAD"))) {
                responder(out, 405, "text/plain", "metodo nao permitido".getBytes(StandardCharsets.UTF_8), true);
                return;
            }
            boolean corpo = partes[0].equals("GET");
            String caminho = partes[1];
            int q = caminho.indexOf('?');
            if (q >= 0) caminho = caminho.substring(0, q);
            if (caminho.equals("/")) {
                String dest = paginaInicial();
                out.write(("HTTP/1.1 302 Found\r\nLocation: " + dest + "\r\nContent-Length: 0\r\nConnection: close\r\n\r\n")
                        .getBytes(StandardCharsets.ISO_8859_1));
                return;
            }
            if (caminho.contains("..") || !caminho.startsWith("/")) {
                responder(out, 404, "text/plain", "nao encontrado".getBytes(StandardCharsets.UTF_8), corpo);
                return;
            }
            byte[] dados;
            try (InputStream arq = fonte.abrir(caminho.substring(1))) {
                dados = bytes(arq); // binário: imagens e sons do noVNC não podem virar texto
            } catch (IOException e) {
                responder(out, 404, "text/plain", "nao encontrado".getBytes(StandardCharsets.UTF_8), corpo);
                return;
            }
            responder(out, 200, tipo(caminho), dados, corpo);
        } catch (IOException ignorado) {
            // cliente foi embora
        }
    }

    static byte[] bytes(InputStream in) throws IOException {
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        byte[] buf = new byte[1 << 14];
        int n;
        while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        return out.toByteArray();
    }

    static String tipo(String caminho) {
        if (caminho.endsWith(".html")) return "text/html";
        if (caminho.endsWith(".js")) return "text/javascript";
        if (caminho.endsWith(".css")) return "text/css";
        if (caminho.endsWith(".svg")) return "image/svg+xml";
        if (caminho.endsWith(".png")) return "image/png";
        if (caminho.endsWith(".ico")) return "image/x-icon";
        if (caminho.endsWith(".json")) return "application/json";
        if (caminho.endsWith(".ogg") || caminho.endsWith(".oga")) return "audio/ogg";
        if (caminho.endsWith(".mp3")) return "audio/mpeg";
        if (caminho.endsWith(".woff2")) return "font/woff2";
        return "application/octet-stream";
    }

    private static void responder(OutputStream out, int codigo, String tipo, byte[] dados, boolean corpo) throws IOException {
        String status = codigo == 200 ? "OK" : codigo == 404 ? "Not Found" : "Method Not Allowed";
        String cab = "HTTP/1.1 " + codigo + " " + status + "\r\nContent-Type: " + tipo
                + (tipo.startsWith("text/") ? "; charset=utf-8" : "")
                + "\r\nContent-Length: " + dados.length + "\r\nCache-Control: no-store\r\nConnection: close\r\n\r\n";
        out.write(cab.getBytes(StandardCharsets.ISO_8859_1));
        if (corpo) out.write(dados);
        out.flush();
    }
}
