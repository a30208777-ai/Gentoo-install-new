package br.gsd.baixador;

/** Testa o GitHubCliente contra o GitHub falso (teste/github_falso.py). */
public class TesteGitHub {
    static int falhas = 0;

    static void ok(boolean c, String nome) {
        System.out.println((c ? "ok   - " : "FALHA - ") + nome);
        if (!c) falhas++;
    }

    public static void main(String[] a) throws Exception {
        String base = a[0];
        GitHubCliente anonimo = new GitHubCliente(base, base, null);
        GitHubCliente.Codigo c = anonimo.pedirCodigo("Ov23teste");
        ok(c.usuario.equals("ABCD-1234") && c.url.equals("https://github.com/login/device"), "pede o código do device flow");
        GitHubCliente.Token t = anonimo.consultarToken("Ov23teste", c);
        ok(t.token == null && "authorization_pending".equals(t.pendente), "espera a pessoa confirmar");
        t = anonimo.consultarToken("Ov23teste", c);
        ok("gho_falso123".equals(t.token), "recebe o token depois de confirmar");

        GitHubCliente gh = new GitHubCliente(base, base, t.token);
        ok(gh.usuario().equals("arthur-teste"), "lê o usuário");
        GitHubCliente.Codespace velho = gh.acharCodespace();
        ok(velho != null && velho.nome.equals("velho-main"), "ignora Codespace de outra branch, acha o da main");
        ok(!velho.configurado() && velho.alteracoes, "percebe que o da main foi criado sem o .devcontainer (e tem alterações)");
        gh.apagar(velho.nome);
        ok(gh.acharCodespace() == null, "apaga o Codespace antigo");
        GitHubCliente.Codespace cs = gh.criarCodespace("basicLinux32gb");
        ok(cs.nome.equals("gsd-abc123") && !cs.disponivel() && cs.branch.equals("main") && cs.configurado(),
                "cria o Codespace na main, já configurado");
        ok(cs.urlTela().equals("https://gsd-abc123-8090.app.github.dev/"), "URL da tela (porta 8090)");
        int voltas = 0;
        while (!cs.disponivel() && voltas++ < 5) cs = gh.ver(cs.nome);
        ok(cs.disponivel(), "espera ficar Available");
        gh.desligar(cs.nome);
        ok(gh.acharCodespace().nome.equals("gsd-abc123") && gh.acharCodespace().estado.equals("Shutdown"), "desliga (e acha o certo)");
        cs = gh.ligar(cs.nome);
        ok(!cs.estado.equals("Shutdown"), "liga de novo");
        try {
            new GitHubCliente(base, base, "token-errado").usuario();
            ok(false, "token inválido");
        } catch (java.io.IOException e) {
            ok(e.getMessage().contains("conecte de novo"), "token inválido pede para conectar de novo");
        }
        ok(GitHubCliente.urlPermitida("https://github.com/login/device")
                && GitHubCliente.urlPermitida("https://x-8090.app.github.dev/")
                && !GitHubCliente.urlPermitida("https://evil.com/")
                && !GitHubCliente.urlPermitida("https://github.com.evil.com/")
                && !GitHubCliente.urlPermitida("http://github.com/"), "navegador só abre GitHub (https)");

        System.out.println(falhas == 0 ? "TODOS OS TESTES PASSARAM" : falhas + " FALHA(S)");
        System.exit(falhas == 0 ? 0 : 1);
    }
}
