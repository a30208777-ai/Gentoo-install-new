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

import org.json.JSONObject;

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

        // --- PNG (RGB) e PPM do print do QEMU ---
        byte[] rgb = new byte[3 * 2 * 3];
        for (int i = 0; i < 6; i++) { rgb[i * 3] = 10; rgb[i * 3 + 1] = 20; rgb[i * 3 + 2] = 30; }
        byte[] png = Png.codificar(3, 2, rgb);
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
        ok(Serie.sessoes("$ echo GSD-SESSAO=$(pgrep -cx xfce4-session)\r\nGSD-SESSAO=0\r\n") == 0
                && Serie.sessoes("GSD-SESSAO=1") == 1 && Serie.sessoes("login: ") == -1,
                "lê pela serial se a área de trabalho já está aberta (o eco do comando não conta)");
        byte[] inat = new byte[8 * 4 * 3];
        inat[(2 * 8 + 3) * 3] = inat[(2 * 8 + 3) * 3 + 1] = inat[(2 * 8 + 3) * 3 + 2] = (byte) 0xAA;
        inat[(2 * 8 + 5) * 3] = inat[(2 * 8 + 5) * 3 + 1] = inat[(2 * 8 + 5) * 3 + 2] = (byte) 0xAA;
        byte[] ativa = inat.clone();
        ativa[(2 * 8 + 6) * 3] = 1; // outra cor: é uma tela de verdade
        ok(Tela.inativa(8, 4, inat) && !Tela.inativa(8, 4, ativa) && !Tela.inativa(8, 4, new byte[8 * 4 * 3]),
                "reconhece a tela \"Display output is not active\" da placa desligada");
        byte[] longe = new byte[8 * 64 * 3];
        longe[0] = 50;
        ok(!Tela.inativa(8, 64, longe), "texto fora do meio = tela de verdade");
        byte[][] pp0 = Tela.ppm("P6\n# x\n2 1\n255\n\u0001\u0002\u0003\u0004\u0005\u0006".getBytes(StandardCharsets.ISO_8859_1));
        ok(pp0[0][1] == 2 && pp0[0][3] == 1 && pp0[1][3] == 4 && pp0[1].length == 6, "lê o PPM do print (com comentário)");
        List<int[]> faixa = Tela.juntarLinhas(new ArrayList<>(Arrays.asList(new int[]{0, 0, 32, 32}, new int[]{32, 0, 32, 32},
                new int[]{96, 0, 32, 32})));
        ok(faixa.size() == 2 && faixa.get(0)[2] == 64, "blocos vizinhos viram um retângulo");
        ok(PonteTela.aceitarChave("dGhlIHNhbXBsZSBub25jZQ==").equals("s3pPLMBiTxaQ9kYGzzhZRbK+xOo="), "chave do WebSocket (RFC 6455)");

        // --- o caminho inteiro: QMP falso -> print pelo FIFO -> página/WebSocket -> toque/teclado ---
        File pasta = Files.createTempDirectory("tela").toFile();
        File rec = new File(pasta, "eventos.txt");
        Object[] r1 = ligar(a[0], rec, "255", "0", "0", pasta, "rec.ppm");
        Tela tela = (Tela) r1[0];
        Process falso = (Process) r1[1];
        ok(tela.quadro >= 1 && tela.largura == 4 && tela.altura == 2 && (tela.fb[0] & 0xFF) == 255 && tela.fb[1] == 0,
                "recebe o print do QEMU pelo FIFO (sem VNC)");
        ok(tela.temPlaca, "com a virtio-gpu desligada, mostra a ramfb e continua olhando a virtio-gpu");
        ok(tela.print("outra") == null && !tela.temPlaca && tela.print()[1][0] == (byte) 255,
                "placa que não existe: não trava o FIFO e fica só na ramfb");
        PonteTela ponte = new PonteTela(tela, "<html>pagina</html>".getBytes(StandardCharsets.UTF_8), 0);
        ponte.iniciar();
        int pp = ponte.portaReal();
        ok(!getJson("http://127.0.0.1:" + pp + "/boot").getBoolean("ativo"), "sem serial: sem tela de carregamento");
        File serialBoot = new File(pasta, "boot.log");
        java.nio.file.Files.write(serialBoot.toPath(), " * Starting dbus ...\r\n [ !! ]\r\n".getBytes(StandardCharsets.UTF_8));
        ponte.serial = serialBoot;
        ponte.avisoBoot = () -> "Continuando da inicialização salva";
        JSONObject bt = getJson("http://127.0.0.1:" + pp + "/boot");
        ok(bt.getBoolean("ativo") && bt.getString("log").contains("[ !! ]") && !bt.getBoolean("pronto")
                && bt.getString("aviso").startsWith("Continuando"), "/boot: o log da serial para a tela de carregamento");
        ponte.novoBoot();
        java.nio.file.Files.write(serialBoot.toPath(), " * Starting elogind ...\r\n".getBytes(StandardCharsets.UTF_8),
                java.nio.file.StandardOpenOption.APPEND);
        JSONObject b2 = getJson("http://127.0.0.1:" + pp + "/boot");
        ok(b2.getInt("geracao") == 1 && b2.getString("log").contains("elogind") && !b2.getString("log").contains("[ !! ]"),
                "reinício: geração nova e só o log do boot novo");
        ok(getJson("http://127.0.0.1:" + pp + "/boot?leve=1").getString("log").isEmpty(), "/boot leve: sem o log");
        ok(!tela.preta(), "tela vermelha não é preta");
        tela.reiniciar();
        ok(new String(java.nio.file.Files.readAllBytes(rec.toPath()), StandardCharsets.UTF_8).contains("system_reset"),
                "reinicia a máquina pelo QMP (system_reset)");

        HttpURLConnection h = (HttpURLConnection) new URL("http://127.0.0.1:" + pp + "/").openConnection();
        ok(h.getResponseCode() == 200 && new String(ServidorBytes.ler(h.getInputStream()), StandardCharsets.UTF_8).contains("pagina"),
                "entrega a página");

        Socket ws = new Socket("127.0.0.1", pp);
        OutputStream o = ws.getOutputStream();
        DataInputStream d = abrirWs(ws, "/ws");
        byte[] msg = lerWs(d);
        ByteBuffer cab = ByteBuffer.wrap(msg);
        ok(cab.get() == 1 && cab.get() == 1 && cab.getShort() == 0 && cab.getShort() == 0 && cab.getShort() == 4
                && cab.getShort() == 2 && (msg[18] & 0xFF) == 0x89, "manda a tela inteira sem a página pedir");
        long t0 = System.currentTimeMillis();
        msg = lerWs(d);
        ok(msg[0] == 3 && System.currentTimeMillis() - t0 > 500, "parado: tique em ~1 s (nunca 0 fps)");

        mandarWs(o, "[{\"t\":\"ponteiro\",\"x\":3,\"y\":1,\"b\":1},{\"t\":\"texto\",\"v\":\":\"}]");
        Thread.sleep(800);
        String ev = new String(Files.readAllBytes(rec.toPath()), StandardCharsets.UTF_8);
        ok(ev.contains("{\"data\": {\"axis\": \"x\", \"value\": 32767}, \"type\": \"abs\"}")
                && ev.contains("{\"data\": {\"button\": \"left\", \"down\": true}, \"type\": \"btn\"}"), "toque chega no QMP");
        int shift = ev.indexOf("\"data\": 42"), ponto = ev.indexOf("\"data\": 53");
        ok(shift >= 0 && ponto > shift, "':' vira Shift + tecla do ; (ABNT2)");
        ws.close();
        ponte.parar();

        // --- versão normal (/opt) + troca para a recuperação ---
        File optEv = new File(pasta, "opt.txt");
        Object[] r2 = ligar(a[0], optEv, "0", "255", "0", pasta, "opt.ppm");
        Tela telaOpt = (Tela) r2[0];
        PonteTela opt = new PonteTela(telaOpt, "<html>opt</html>".getBytes(StandardCharsets.UTF_8), 0); // faz o papel do /opt/gsd
        opt.iniciar();
        Vigia vigia = new Vigia(opt.portaReal());
        vigia.checar();
        PonteTela ponte2 = new PonteTela(tela, "<html>pagina</html>".getBytes(StandardCharsets.UTF_8), 0, vigia);
        ponte2.iniciar();
        int p2 = ponte2.portaReal();
        JSONObject e = getJson("http://127.0.0.1:" + p2 + "/estado");
        ok("normal".equals(e.getString("modo")) && "g".equals(e.getString("fonte")), "/opt respondendo: versão normal");
        JSONObject eg = getJson("http://127.0.0.1:" + p2 + "/g/estado");
        ok(eg.getInt("largura") == 4 && !eg.has("modo"), "/g/estado vem do /opt");
        Socket ws2 = new Socket("127.0.0.1", p2);
        DataInputStream d2 = abrirWs(ws2, "/g/ws");
        byte[] m2 = lerWs(d2);
        ok(m2[0] == 1 && (m2[18] & 0xFF) == 0x89, "WebSocket do /opt passa pelo repasse /g/ws");
        mandarWs(ws2.getOutputStream(), "[{\"t\":\"ponteiro\",\"x\":1,\"y\":1,\"b\":4}]");
        Thread.sleep(800);
        ok(new String(Files.readAllBytes(optEv.toPath()), StandardCharsets.UTF_8).contains("\"right\""),
                "toque pelo /g/ws chega no /opt (e não na recuperação)");
        ws2.close();
        opt.parar();
        telaOpt.fechar();
        ((Process) r2[1]).destroy();
        for (int i = 0; i < Vigia.FALHAS_PARA_TROCAR; i++) vigia.checar();
        e = getJson("http://127.0.0.1:" + p2 + "/estado");
        ok("recuperacao".equals(e.getString("modo")) && e.getString("fonte").isEmpty()
                && e.getString("aviso").contains("versão de recuperação") && e.getInt("aviso_id") == 1,
                "/opt caiu: troca para a recuperação e explica");
        vigia.registrar(true);
        ok("normal".equals(vigia.modo) && vigia.avisoId == 2, "/opt voltou: volta para a normal");
        ponte2.parar();

        // --- estado salvo passo a passo (snapshots do QEMU: memória + disco juntos) ---
        File pv = new File(pasta, "vm");
        pv.mkdirs();
        File iso = new File(pasta, "gsd-arm64.iso"), disco = new File(pv, "disco.qcow2");
        Files.write(iso.toPath(), new byte[]{1, 2, 3});
        Files.write(disco.toPath(), new byte[200_000]);
        Files.write(new File(pv, "estado.bin").toPath(), new byte[]{9});
        Estado est = new Estado(pv);
        ok(!new File(pv, "estado.bin").exists(), "a hibernação antiga (estado.bin) é apagada");
        String chave = Estado.chave(iso, 2048, 3, 7);
        ok(tela.snapshot("snapshot-save", Estado.tag("linux"), 10_000) == null, "salva o passo (snapshot-save)");
        Thread.sleep(300);
        String rec1 = new String(Files.readAllBytes(rec.toPath()), StandardCharsets.UTF_8);
        ok(rec1.contains("\"tag\": \"gsd-linux\"") && rec1.contains("\"vmstate\": \"disco\"")
                && rec1.contains("\"devices\": [\"disco\"]"), "memória e disco no mesmo snapshot (nó disco)");
        ok("disco cheio".equals(tela.snapshot("snapshot-save", "gsd-falha", 10_000)), "erro do snapshot volta como texto");
        est.registrar(chave, "linux", disco);
        ok("linux".equals(est.passoQueServe(chave, disco)) && Estado.argumentos("linux").get(1).equals("gsd-linux"),
                "passo do boot serve para a mesma máquina (-loadvm gsd-linux)");
        Files.write(disco.toPath(), new byte[300_000]);
        ok("linux".equals(est.passoQueServe(chave, disco)), "passo do meio do boot serve mesmo com o disco mudado");
        ok(est.passoQueServe(Estado.chave(iso, 4096, 3, 7), disco) == null
                && est.passoQueServe(Estado.chave(iso, 2048, 3, 8), disco) == null,
                "outra memória ou outra versão do app: não serve");
        est.registrar(chave, "area", disco);
        ok("area".equals(est.passoQueServe(chave, disco)), "área de trabalho salva e disco igual: continua dali");
        Files.write(disco.toPath(), new byte[400_000]);
        ok(est.passoQueServe(chave, disco) == null, "o disco mudou depois da área de trabalho: NÃO volta (não perde arquivo)");
        est.registrar(chave, "hibernar", disco);
        disco.setLastModified(disco.lastModified() - 60_000);
        ok(est.passoQueServe(chave, disco) == null, "hibernou mas o disco mudou ao sair: não volta");
        est.carimbarDisco(disco);
        ok("hibernar".equals(est.passoQueServe(chave, disco)) && "hibernar".equals(est.passo()),
                "carimbo depois de sair: continua da hibernação");
        ok(tela.snapshot("snapshot-delete", Estado.tag("linux"), 10_000) == null, "apaga o passo anterior");
        tela.sair();
        Thread.sleep(300);
        ok(new String(Files.readAllBytes(rec.toPath()), StandardCharsets.UTF_8).contains("quit"), "hibernar: sai pelo QMP");
        ok(String.join(" ", Serie.voltou(123)).contains("date -s @123") && String.join(" ", Serie.voltou(1)).contains("chvt 7"),
                "depois de voltar: acerta o relógio e redesenha a tela");
        est.apagar();
        ok(!est.existe(), "esquecer apaga o estado");
        tela.fechar();
        falso.destroy();

        System.out.println(falhas == 0 ? "TODOS OS TESTES PASSARAM" : falhas + " FALHA(S)");
        System.exit(falhas == 0 ? 0 : 1);
    }

    /** Liga um QMP falso de uma cor e uma Tela ligada nele (print pelo FIFO). */
    static Object[] ligar(String script, File eventos, String r, String g, String b, File pasta, String nome) throws Exception {
        int porta;
        try (ServerSocket s = new ServerSocket(0)) { porta = s.getLocalPort(); }
        Process p = new ProcessBuilder("python3", script, String.valueOf(porta), eventos.getPath(), r, g, b).inheritIO().start();
        File cano = new File(pasta, nome);
        boolean fifo = new ProcessBuilder("mkfifo", cano.getPath()).start().waitFor() == 0;
        Tela t = new Tela("br", cano, fifo);
        t.temPlaca = true; // a virtio-gpu do falso está "desligada": o print tem que vir da ramfb
        t.conectar("127.0.0.1", porta, 10_000);
        Thread th = new Thread(t::rodar);
        th.setDaemon(true);
        th.start();
        long ate = System.currentTimeMillis() + 5000;
        while (t.quadro < 1 && System.currentTimeMillis() < ate) Thread.sleep(50);
        return new Object[]{t, p};
    }

    static JSONObject getJson(String url) throws Exception {
        HttpURLConnection h = (HttpURLConnection) new URL(url).openConnection();
        return new JSONObject(new String(ServidorBytes.ler(h.getInputStream()), StandardCharsets.UTF_8));
    }

    static DataInputStream abrirWs(Socket ws, String caminho) throws Exception {
        OutputStream o = ws.getOutputStream();
        o.write(("GET " + caminho + " HTTP/1.1\r\nHost: x\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n"
                + "Sec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\nSec-WebSocket-Version: 13\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
        DataInputStream d = new DataInputStream(ws.getInputStream());
        ByteArrayOutputStream resp = new ByteArrayOutputStream();
        while (!resp.toString("ISO-8859-1").endsWith("\r\n\r\n")) resp.write(d.readUnsignedByte());
        ok(resp.toString("ISO-8859-1").startsWith("HTTP/1.1 101") && resp.toString("ISO-8859-1").contains("s3pPLMBiTxaQ9kYGzzhZRbK+xOo="),
                "aceita o WebSocket " + caminho);
        return d;
    }

    static void mandarWs(OutputStream o, String texto) throws Exception {
        byte[] json = texto.getBytes(StandardCharsets.UTF_8);
        byte[] masc = {1, 2, 3, 4};
        ByteArrayOutputStream q = new ByteArrayOutputStream();
        q.write(0x81);
        q.write(0x80 | json.length);
        q.write(masc);
        for (int i = 0; i < json.length; i++) q.write(json[i] ^ masc[i % 4]);
        o.write(q.toByteArray());
        o.flush();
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
