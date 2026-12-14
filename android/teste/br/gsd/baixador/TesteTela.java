package br.gsd.baixador;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.File;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URL;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.zip.Inflater;

/** Visualizador próprio do app (no lugar do noVNC): teclado, PNG, regiões e o caminho inteiro. */
public class TesteTela {
    static int falhas = 0;

    static void ok(boolean c, String nome) {
        System.out.println((c ? "ok   - " : "FALHA - ") + nome);
        if (!c) falhas++;
    }

    static boolean contem(byte[] tudo, byte[] parte) {
        outer:
        for (int i = 0; i + parte.length <= tudo.length; i++) {
            for (int j = 0; j < parte.length; j++) if (tudo[i + j] != parte[j]) continue outer;
            return true;
        }
        return false;
    }

    public static void main(String[] a) throws Exception {
        // --- teclado (igual ao start.py) ---
        java.util.Map<String, Teclado.Passo[]> br = Teclado.mapa("br"), us = Teclado.mapa("us");
        ok(br.get(":")[0].code == 0x35 && br.get(":")[0].shift, "ABNT2 ':' = Shift + tecla do ;");
        ok(br.get("#")[0].code == 0x04 && br.get("#")[0].shift, "ABNT2 '#' = Shift + 3");
        ok(br.get("ç")[0].code == 0x27 && br.get("/")[0].code == 0x73, "ABNT2 ç e / (tecla extra)");
        ok(br.get("ã").length == 2 && br.get("ã")[0].code == 0x28 && br.get("ã")[1].code == 0x1E, "ã = ~ morta + a");
        ok(br.get("Á")[1].shift && br.get("~")[1].code == 0x39, "Á com Shift; ~ sozinho = morta + espaço");
        ok(us.get(":")[0].code == 0x27 && !us.containsKey("ç"), "layout US");
        ok(Teclado.keysym('a') == 0x61 && Teclado.keysym(0x20AC) == 0x010020AC, "keysym");

        // --- PNG ---
        byte[] rgbx = new byte[3 * 2 * 4];
        for (int i = 0; i < 6; i++) { rgbx[i * 4] = 10; rgbx[i * 4 + 1] = 20; rgbx[i * 4 + 2] = 30; }
        byte[] png = Png.codificar(3, 2, rgbx);
        int idat = 0;
        for (int i = 0; i < png.length - 4; i++) if (png[i] == 'I' && png[i + 1] == 'D' && png[i + 2] == 'A' && png[i + 3] == 'T') idat = i;
        int n = ByteBuffer.wrap(png, idat - 4, 4).getInt();
        Inflater inf = new Inflater();
        inf.setInput(png, idat + 4, n);
        byte[] cru = new byte[100];
        int m = inf.inflate(cru);
        ok(png[0] == (byte) 0x89 && m == 20 && cru[0] == 0 && cru[1] == 10 && cru[2] == 20 && cru[3] == 30, "PNG válido");

        // --- o que mandar ---
        List<int[]> dano = new ArrayList<>(Arrays.asList(new int[]{1000, 700, 10, 10}, new int[]{100, 100, 10, 10}));
        ok(PonteTela.planejar(dano, 1280, 800, 105, 105).get(0)[0] == 100, "a região do toque vai primeiro");
        List<int[]> muitos = new ArrayList<>();
        for (int x = 0; x < 400; x += 10) muitos.add(new int[]{x, 10, 4, 4});
        int[] um = PonteTela.planejar(muitos, 1280, 800, 0, 0).get(0);
        ok(PonteTela.planejar(muitos, 1280, 800, 0, 0).size() == 1 && um[2] == 394, "muitos pedaços viram um");
        ok(PonteTela.planejar(new ArrayList<>(Arrays.<int[]>asList(new int[]{0, 0, 1280, 700})), 1280, 800, 0, 0).get(0)[3] == 800,
                "quase tudo vira a tela inteira");
        ok(PonteTela.aceitarChave("dGhlIHNhbXBsZSBub25jZQ==").equals("s3pPLMBiTxaQ9kYGzzhZRbK+xOo="), "chave do WebSocket (RFC 6455)");

        // --- o caminho inteiro: VNC falso -> visualizador -> página/WebSocket -> toque/teclado ---
        int pv;
        try (ServerSocket s = new ServerSocket(0)) { pv = s.getLocalPort(); }
        File recebido = File.createTempFile("vnc", ".bin");
        Process falso = new ProcessBuilder("python3", a[0], String.valueOf(pv), recebido.getPath()).inheritIO().start();
        TelaVnc tela = new TelaVnc("br");
        tela.conectar("127.0.0.1", pv, 10_000);
        Thread leitor = new Thread(tela::rodar);
        leitor.setDaemon(true);
        leitor.start();
        PonteTela ponte = new PonteTela(tela, "<html>pagina</html>".getBytes(StandardCharsets.UTF_8), 0);
        ponte.iniciar();
        int pp = ponte.portaReal();
        long ate = System.currentTimeMillis() + 5000;
        while (tela.quadro < 1 && System.currentTimeMillis() < ate) Thread.sleep(50);
        ok(tela.quadro >= 1 && tela.largura == 4 && tela.ext && (tela.fb[0] & 0xFF) == 255, "recebe a tela do VNC");

        HttpURLConnection h = (HttpURLConnection) new URL("http://127.0.0.1:" + pp + "/").openConnection();
        ok(h.getResponseCode() == 200 && new String(ServidorBytes.ler(h.getInputStream()), StandardCharsets.UTF_8).contains("pagina"),
                "entrega a página");

        Socket ws = new Socket("127.0.0.1", pp);
        OutputStream o = ws.getOutputStream();
        o.write(("GET /ws HTTP/1.1\r\nHost: x\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n"
                + "Sec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\nSec-WebSocket-Version: 13\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
        DataInputStream d = new DataInputStream(ws.getInputStream());
        ByteArrayOutputStream resp = new ByteArrayOutputStream();
        while (!resp.toString("ISO-8859-1").endsWith("\r\n\r\n")) resp.write(d.readUnsignedByte());
        ok(resp.toString("ISO-8859-1").startsWith("HTTP/1.1 101") && resp.toString("ISO-8859-1").contains("s3pPLMBiTxaQ9kYGzzhZRbK+xOo="),
                "aceita o WebSocket");
        byte[] msg = lerWs(d);
        ByteBuffer cab = ByteBuffer.wrap(msg);
        ok(cab.get() == 1 && cab.get() == 1 && cab.getShort() == 0 && cab.getShort() == 0 && cab.getShort() == 4
                && cab.getShort() == 2 && (msg[18] & 0xFF) == 0x89, "manda a tela inteira sem a página pedir");
        long t0 = System.currentTimeMillis();
        msg = lerWs(d);
        ok(msg[0] == 3 && System.currentTimeMillis() - t0 > 500, "parado: tique em ~1 s (nunca 0 fps)");

        byte[] json = "[{\"t\":\"ponteiro\",\"x\":2,\"y\":1,\"b\":1},{\"t\":\"texto\",\"v\":\":\"}]".getBytes(StandardCharsets.UTF_8);
        byte[] masc = {1, 2, 3, 4};
        ByteArrayOutputStream q = new ByteArrayOutputStream();
        q.write(0x81);
        q.write(0x80 | json.length);
        q.write(masc);
        for (int i = 0; i < json.length; i++) q.write(json[i] ^ masc[i % 4]);
        o.write(q.toByteArray());
        o.flush();
        Thread.sleep(800);
        byte[] r = Files.readAllBytes(recebido.toPath());
        ok(contem(r, new byte[]{5, 1, 0, 2, 0, 1}), "toque chega no VNC");
        ok(contem(r, ByteBuffer.allocate(12).put((byte) 255).put((byte) 0).putShort((short) 1).putInt(0xFFE1).putInt(0x2A).array())
                && contem(r, ByteBuffer.allocate(12).put((byte) 255).put((byte) 0).putShort((short) 1).putInt(':').putInt(0x35).array()),
                "':' vira Shift + tecla do ; (ABNT2)");
        ws.close();
        ponte.parar();
        tela.fechar();
        falso.destroy();

        System.out.println(falhas == 0 ? "TODOS OS TESTES PASSARAM" : falhas + " FALHA(S)");
        System.exit(falhas == 0 ? 0 : 1);
    }

    static byte[] lerWs(DataInputStream d) throws Exception {
        d.readUnsignedByte();
        long n = d.readUnsignedByte() & 0x7F;
        if (n == 126) n = d.readUnsignedShort();
        else if (n == 127) n = d.readLong();
        byte[] b = new byte[(int) n];
        d.readFully(b);
        return b;
    }

}
