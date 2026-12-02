package br.gsd.baixador;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** Lê o índice das ISOs e escolhe a melhor para o celular (sem nada de tela: testável). */
public final class Escolha {

    /** Folga além do tamanho da ISO: a maior parte (juntar as partes) + 256 MB. */
    static final long FOLGA = 256L * 1024 * 1024;
    static final long RAM_MINIMA = 2L * 1024 * 1024 * 1024;

    public static final class Parte {
        public final String url;
        public final long tamanho;

        Parte(String url, long tamanho) {
            this.url = url;
            this.tamanho = tamanho;
        }
    }

    public static final class Iso {
        public final String arch, nome, sha256, boot, descricao;
        public final long tamanho;
        public final List<Parte> partes;
        final String json;

        Iso(JSONObject o) throws JSONException {
            arch = o.getString("arch");
            nome = o.getString("nome");
            sha256 = o.getString("sha256").toLowerCase(Locale.ROOT);
            tamanho = o.getLong("tamanho");
            boot = o.optString("boot", "");
            descricao = o.optString("descricao", "");
            partes = new ArrayList<>();
            JSONArray ps = o.getJSONArray("partes");
            for (int i = 0; i < ps.length(); i++) {
                JSONObject p = ps.getJSONObject(i);
                partes.add(new Parte(p.getString("url"), p.getLong("tamanho")));
            }
            if (partes.isEmpty()) throw new JSONException("ISO sem partes: " + nome);
            json = o.toString();
        }

        public long maiorParte() {
            long m = 0;
            for (Parte p : partes) m = Math.max(m, p.tamanho);
            return m;
        }

        /** Espaço que o download precisa: ISO inteira + a maior parte (ao juntar) + folga. */
        public long espacoNecessario() {
            return tamanho + maiorParte() + FOLGA;
        }

        public static Iso deJson(String s) throws JSONException {
            return new Iso(new JSONObject(s));
        }

        public String paraJson() {
            return json;
        }
    }

    public static final class Avaliacao {
        public final Iso iso;
        public final boolean compativel;
        public final String motivo;

        Avaliacao(Iso iso, boolean compativel, String motivo) {
            this.iso = iso;
            this.compativel = compativel;
            this.motivo = motivo;
        }
    }

    public static final class Resultado {
        public final String archCelular; // null = processador sem ISO (ex.: 32 bits)
        public final Iso recomendada; // null = nenhuma serve
        public final String resumo;
        public final boolean semEspaco;
        public final String detalheEspaco;
        public final List<Avaliacao> avaliacoes;

        Resultado(String archCelular, Iso recomendada, String resumo, boolean semEspaco,
                  String detalheEspaco, List<Avaliacao> avaliacoes) {
            this.archCelular = archCelular;
            this.recomendada = recomendada;
            this.resumo = resumo;
            this.semEspaco = semEspaco;
            this.detalheEspaco = detalheEspaco;
            this.avaliacoes = avaliacoes;
        }
    }

    private Escolha() {
    }

    public static List<Iso> lerIndice(String json) throws JSONException {
        JSONArray a = new JSONObject(json).getJSONArray("isos");
        List<Iso> isos = new ArrayList<>();
        for (int i = 0; i < a.length(); i++) isos.add(new Iso(a.getJSONObject(i)));
        return isos;
    }

    /** ABI do Android -> arquitetura da ISO do Gentoo. */
    static String archDoAbi(String abi) {
        if (abi == null) return null;
        switch (abi) {
            case "arm64-v8a":
                return "arm64";
            case "x86_64":
                return "amd64";
            default:
                return null;
        }
    }

    /**
     * @param abis     Build.SUPPORTED_ABIS (em ordem de preferência)
     * @param livre    bytes livres onde a ISO será salva
     * @param ram      memória total do celular
     */
    public static Resultado escolher(String[] abis, long livre, long ram, List<Iso> isos) {
        String archCel = null;
        for (String abi : abis) {
            archCel = archDoAbi(abi);
            if (archCel != null) break;
        }
        String abiPrincipal = abis.length > 0 ? abis[0] : "desconhecido";

        List<Avaliacao> av = new ArrayList<>();
        Iso rec = null;
        for (Iso iso : isos) {
            if (archCel == null) {
                av.add(new Avaliacao(iso, false, "O processador do celular (" + abiPrincipal
                        + ") não roda esta ISO, que é " + iso.arch + " (64 bits)."));
            } else if (archCel.equals(iso.arch)) {
                av.add(new Avaliacao(iso, true, "Feita para o processador deste celular (" + abiPrincipal + ")."));
                if (rec == null) rec = iso;
            } else {
                av.add(new Avaliacao(iso, false, "Feita para " + iso.arch + "; o celular é " + archCel + "."));
            }
        }

        if (rec == null) {
            String r = archCel == null
                    ? "Nenhuma ISO serve para o processador deste celular (" + abiPrincipal + ")."
                    : "Ainda não existe ISO para " + archCel + ".";
            return new Resultado(archCel, null, r, false, "", av);
        }

        StringBuilder r = new StringBuilder("Recomendada: " + rec.nome + " (" + humano(rec.tamanho) + ").");
        if (ram > 0 && ram < RAM_MINIMA) {
            r.append(" Atenção: o celular tem só ").append(humano(ram))
                    .append(" de memória; o Gentoo com XFCE fica lento numa máquina virtual com menos de 2 GB.");
        }
        long precisa = rec.espacoNecessario();
        boolean semEspaco = livre < precisa;
        String detalhe = semEspaco
                ? "(precisa " + humano(precisa) + ", livre " + humano(livre) + ")"
                : "";
        return new Resultado(archCel, rec, r.toString(), semEspaco, detalhe, av);
    }

    /** Mesmo formato do gsd_humano do sistema: "1.5 GB". */
    public static String humano(long b) {
        String[] u = {"B", "KB", "MB", "GB", "TB"};
        double v = b;
        int i = 0;
        while (v >= 1024 && i < u.length - 1) {
            v /= 1024;
            i++;
        }
        return i == 0 ? String.format(Locale.ROOT, "%d %s", b, u[i])
                : String.format(Locale.ROOT, "%.1f %s", v, u[i]);
    }

    /** Texto da tela SEM ESPAÇO, igual ao do Gentoo Sob Demanda ({e} = detalhe). */
    public static String textoSemEspaco(String detalhe) {
        return "ESTOU SEM ESPAÇO PARA COLOCAR O GENTOO {e}".replace("{e}", detalhe);
    }
}
