import br.gsd.baixador.Escolha;
import java.util.List;

/** Testes da escolha da ISO (rodam na JVM, com as classes do Android só para org.json). */
public class TesteEscolha {
    static int falhas = 0;

    static void ok(boolean c, String nome) {
        System.out.println((c ? "ok   - " : "FALHA - ") + nome);
        if (!c) falhas++;
    }

    static final long GB = 1L << 30;
    static final String INDICE = "{\"versao\":\"t\",\"isos\":["
            + "{\"arch\":\"amd64\",\"nome\":\"gsd-amd64.iso\",\"tamanho\":3000000000,\"sha256\":\"AB\",\"boot\":\"BIOS e UEFI\","
            + "\"partes\":[{\"url\":\"https://x/a1\",\"tamanho\":2000000000},{\"url\":\"https://x/a2\",\"tamanho\":1000000000}]},"
            + "{\"arch\":\"arm64\",\"nome\":\"gsd-arm64.iso\",\"tamanho\":2800000000,\"sha256\":\"cd\",\"boot\":\"UEFI\","
            + "\"partes\":[{\"url\":\"https://x/b1\",\"tamanho\":2000000000},{\"url\":\"https://x/b2\",\"tamanho\":800000000}]}]}";

    public static void main(String[] a) throws Exception {
        List<Escolha.Iso> isos = Escolha.lerIndice(INDICE);
        ok(isos.size() == 2, "lê as duas ISOs");
        ok(isos.get(0).sha256.equals("ab"), "sha256 em minúsculas");
        ok(isos.get(1).espacoNecessario() == 2800000000L + 2000000000L + (256L << 20), "espaço = ISO + maior parte + folga");

        Escolha.Resultado r = Escolha.escolher(new String[]{"arm64-v8a", "armeabi-v7a", "armeabi"}, 100 * GB, 8 * GB, isos);
        ok(r.recomendada != null && r.recomendada.arch.equals("arm64"), "celular ARM64 -> ISO arm64");
        ok(!r.semEspaco, "com espaço, não abre SEM ESPAÇO");
        ok(r.avaliacoes.get(0).motivo.contains("o celular é arm64"), "explica por que a amd64 não serve");

        r = Escolha.escolher(new String[]{"x86_64", "x86"}, 100 * GB, 8 * GB, isos);
        ok(r.recomendada != null && r.recomendada.arch.equals("amd64"), "celular/emulador x86_64 -> ISO amd64");

        r = Escolha.escolher(new String[]{"armeabi-v7a", "armeabi"}, 100 * GB, 8 * GB, isos);
        ok(r.recomendada == null && r.resumo.contains("armeabi-v7a"), "celular 32 bits -> nenhuma serve");

        r = Escolha.escolher(new String[]{"arm64-v8a"}, 3 * GB, 8 * GB, isos);
        ok(r.semEspaco, "pouco espaço -> SEM ESPAÇO");
        ok(Escolha.textoSemEspaco(r.detalheEspaco).startsWith("ESTOU SEM ESPAÇO PARA COLOCAR O GENTOO (precisa 4.7 GB, livre 3.0 GB)"),
                "texto da tela SEM ESPAÇO: " + Escolha.textoSemEspaco(r.detalheEspaco));

        r = Escolha.escolher(new String[]{"arm64-v8a"}, 100 * GB, GB, isos);
        ok(r.resumo.contains("1.0 GB de memória"), "avisa pouca memória");

        ok(Escolha.humano(1610612736L).equals("1.5 GB"), "humano igual ao do sistema");

        try {
            Escolha.lerIndice("{\"isos\":[{\"arch\":\"arm64\",\"nome\":\"x\",\"tamanho\":1,\"sha256\":\"a\",\"partes\":[]}]}");
            ok(false, "recusa ISO sem partes");
        } catch (org.json.JSONException e) {
            ok(true, "recusa ISO sem partes");
        }

        System.out.println(falhas == 0 ? "TODOS OS TESTES PASSARAM" : falhas + " FALHA(S)");
        System.exit(falhas == 0 ? 0 : 1);
    }
}
