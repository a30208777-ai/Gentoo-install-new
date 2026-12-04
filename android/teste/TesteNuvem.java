import br.gsd.baixador.NuvemCliente;
import java.io.File;
import java.io.FileOutputStream;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.Random;

/** Testa o cliente do APK contra a API gsd-nuvem rodando em localhost (Supabase falso). */
public class TesteNuvem {
    static int falhas = 0;

    static void ok(boolean c, String nome) {
        System.out.println((c ? "ok   - " : "FALHA - ") + nome);
        if (!c) falhas++;
    }

    static File aleatorio(File dir, String nome, int bytes, long semente) throws Exception {
        byte[] b = new byte[bytes];
        new Random(semente).nextBytes(b);
        File f = new File(dir, nome);
        try (FileOutputStream o = new FileOutputStream(f)) { o.write(b); }
        return f;
    }

    public static void main(String[] a) throws Exception {
        String url = a[0], token = a[1];
        File dir = Files.createTempDirectory("nuvem").toFile();
        final long MB = 1024 * 1024;

        try {
            new NuvemCliente(url, "token-errado-xxxxxxxxxxxx").estado();
            ok(false, "token errado é recusado");
        } catch (java.io.IOException e) {
            ok(e.getMessage().contains("token recusado"), "token errado é recusado");
        }

        NuvemCliente n = new NuvemCliente(url, token);
        ok(!n.estado().getBoolean("existe"), "começa sem disco");

        File d1 = aleatorio(dir, "disco1.qcow2", (int) (5 * MB + 123), 1);
        final int[] chamadas = {0};
        n.enviar(d1, MB, false, (fase, feito, total) -> chamadas[0]++);
        ok(n.estado().getJSONObject("disco").getInt("partes") == 6, "enviou em 6 partes de 1 MB");
        ok(chamadas[0] > 0, "mostra progresso");

        File baixado = new File(dir, "baixado.qcow2");
        n.baixar(baixado, null);
        ok(Arrays.equals(Files.readAllBytes(d1.toPath()), Files.readAllBytes(baixado.toPath())),
                "o disco baixado é idêntico ao enviado");

        // cota de 12 MB: o disco antigo (5 MB) + um novo de 8 MB não cabem juntos
        File d2 = aleatorio(dir, "disco2.qcow2", (int) (8 * MB), 2);
        try {
            n.enviar(d2, MB, false, null);
            ok(false, "sem espaço é avisado");
        } catch (NuvemCliente.SemEspaco e) {
            ok(e.detalhe.startsWith("(precisa 8.0 MB, livre"), "sem espaço é avisado: " + e.detalhe);
            ok(e.cabeSemOAntigo, "avisa que cabe apagando o antigo");
        }
        n.enviar(d2, MB, true, null);
        n.baixar(baixado, null);
        ok(Arrays.equals(Files.readAllBytes(d2.toPath()), Files.readAllBytes(baixado.toPath())),
                "substituiu o disco antigo pelo novo");

        File grande = aleatorio(dir, "grande.qcow2", (int) (20 * MB), 3);
        try {
            n.enviar(grande, 4 * MB, true, null);
            ok(false, "disco maior que a cota");
        } catch (NuvemCliente.SemEspaco e) {
            ok(!e.cabeSemOAntigo, "disco maior que a cota inteira: nem apagando o antigo");
        }

        System.out.println(falhas == 0 ? "TODOS OS TESTES PASSARAM" : falhas + " FALHA(S)");
        System.exit(falhas == 0 ? 0 : 1);
    }
}
