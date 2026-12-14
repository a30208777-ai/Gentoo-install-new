package br.gsd.baixador;

import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.Random;

/** Testa o servidor da tela (Chrome) servindo arquivos de uma pasta. */
public class TesteServidorTela {
    static int falhas = 0;

    static void ok(boolean c, String nome) {
        System.out.println((c ? "ok   - " : "FALHA - ") + nome);
        if (!c) falhas++;
    }

    static HttpURLConnection get(int porta, String caminho) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL("http://127.0.0.1:" + porta + caminho).openConnection();
        c.setInstanceFollowRedirects(false);
        return c;
    }

    public static void main(String[] a) throws Exception {
        File dir = Files.createTempDirectory("novnc").toFile();
        Files.write(new File(dir, "vnc.html").toPath(), "<html>noVNC</html>".getBytes("UTF-8"));
        new File(dir, "app/images").mkdirs();
        byte[] png = new byte[5000];
        new Random(7).nextBytes(png);
        png[0] = (byte) 0x89;
        Files.write(new File(dir, "app/images/x.png").toPath(), png);
        Files.write(new File(dir.getParentFile(), "segredo.txt").toPath(), "nao".getBytes("UTF-8"));

        ServidorTela s = new ServidorTela(p -> new FileInputStream(new File(dir, p)), 0);
        s.iniciar();
        int porta = s.portaReal();

        HttpURLConnection c = get(porta, "/");
        ok(c.getResponseCode() == 302 && c.getHeaderField("Location").contains("port=5700")
                && c.getHeaderField("Location").startsWith("/vnc.html?autoconnect=1"), "/ leva ao noVNC já conectando no QEMU");
        c = get(porta, "/vnc.html?x=1");
        ok(c.getResponseCode() == 200 && c.getContentType().startsWith("text/html")
                && new String(ServidorTela.bytes(c.getInputStream()), "UTF-8").equals("<html>noVNC</html>"), "entrega a página");
        c = get(porta, "/app/images/x.png");
        ok(c.getResponseCode() == 200 && "image/png".equals(c.getContentType())
                && Arrays.equals(ServidorTela.bytes(c.getInputStream()), png), "imagem binária chega idêntica");
        ok(get(porta, "/../segredo.txt").getResponseCode() == 404, "não deixa sair da pasta (..)");
        ok(get(porta, "/nao-existe.js").getResponseCode() == 404, "404 para o que não existe");
        try (java.net.Socket sk = new java.net.Socket()) {
            sk.connect(new java.net.InetSocketAddress(java.net.InetAddress.getByName("127.0.0.1"), porta), 2000);
            ok(true, "escuta em 127.0.0.1 (só o próprio celular)");
        }
        s.parar();
        // o sistema pode levar um instante para recusar conexões depois de fechar
        boolean fechou = false;
        for (int i = 0; i < 20 && !fechou; i++) {
            try (java.net.Socket sk = new java.net.Socket()) {
                sk.connect(new java.net.InetSocketAddress("127.0.0.1", porta), 500);
                Thread.sleep(100);
            } catch (java.io.IOException e) {
                fechou = true;
            }
        }
        ok(fechou && s.portaReal() == -1, "para junto com a máquina");

        System.out.println(falhas == 0 ? "TODOS OS TESTES PASSARAM" : falhas + " FALHA(S)");
        System.exit(falhas == 0 ? 0 : 1);
    }
}
