package br.gsd.baixador;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import org.json.JSONException;
import org.json.JSONObject;

/**
 * Estado salvo da máquina, passo a passo: terminou um passo -> salva -> próximo.
 *
 * Cada passo é um snapshot do QEMU dentro do próprio disco (qcow2): memória, processador emulado,
 * dispositivos E o disco, todos do mesmo instante. Fica só o último (o anterior é apagado).
 *   linux     o Linux começou a ligar (o systemd ou o OpenRC apareceu)
 *   servicos  os serviços ligaram (apareceu o login)
 *   area      a área de trabalho abriu
 *   hibernar  o app desligou a máquina (salvou tudo antes de sair)
 *
 * Voltar para um snapshot volta o disco também. Por isso:
 *   - linux/servicos (no meio do boot) sempre servem: o que se perde é só o que o boot escreveu;
 *   - area/hibernar só servem se o disco NÃO mudou depois de salvar (tamanho e data iguais).
 *     Assim nunca volta para trás um arquivo da pessoa: se mudou, liga do jeito normal.
 * E nunca serve para outra ISO, outra memória, outros núcleos ou outra versão do app.
 */
final class Estado {

    static final String[] PASSOS = {"linux", "servicos", "area", "hibernar"};

    final File info;  // estado.json: de qual máquina é, qual passo, e como o disco estava

    Estado(File pasta) {
        this.info = new File(pasta, "estado.json");
        // a hibernação antiga (arquivo de memória separado) não é mais usada
        //noinspection ResultOfMethodCallIgnored
        new File(pasta, "estado.bin").delete();
        //noinspection ResultOfMethodCallIgnored
        new File(pasta, "estado.bin.novo").delete();
    }

    static String tag(String passo) {
        return "gsd-" + passo;
    }

    /** Os passos do meio do boot: voltar para eles nunca perde arquivo da pessoa. */
    static boolean doBoot(String passo) {
        return "linux".equals(passo) || "servicos".equals(passo);
    }

    static String nome(String passo) {
        switch (passo == null ? "" : passo) {
            case "linux": return "o Linux começando a ligar";
            case "servicos": return "os serviços ligados";
            case "area": return "a área de trabalho aberta";
            case "hibernar": return "como estava quando desligou";
            default: return passo;
        }
    }

    /** Identidade da máquina: se qualquer coisa mudar, o estado salvo não serve mais. */
    static String chave(File iso, long mem, int cpus, long versaoApp) {
        try {
            JSONObject j = new JSONObject();
            j.put("iso", iso == null ? "" : iso.getPath());
            j.put("iso_tamanho", iso == null ? 0 : iso.length());
            j.put("iso_data", iso == null ? 0 : iso.lastModified());
            j.put("mem", mem);
            j.put("cpus", cpus);
            j.put("app", versaoApp);
            return j.toString();
        } catch (JSONException e) {
            throw new IllegalStateException(e);
        }
    }

    boolean existe() {
        return info.isFile();
    }

    private JSONObject ler() {
        try (FileInputStream in = new FileInputStream(info)) {
            return new JSONObject(new String(ServidorBytes.ler(in), StandardCharsets.UTF_8));
        } catch (IOException | JSONException e) {
            return null;
        }
    }

    /** O último passo salvo (ou null). */
    String passo() {
        JSONObject j = ler();
        return j == null ? null : j.optString("passo", null);
    }

    /** O passo que dá para continuar agora, nesta máquina e com este disco (ou null). */
    String passoQueServe(String chave, File disco) {
        JSONObject j = ler();
        if (j == null || !chave.equals(j.optString("chave"))) return null;
        String p = j.optString("passo", "");
        if (doBoot(p)) return p;
        if (("area".equals(p) || "hibernar".equals(p))
                && j.optLong("disco_tamanho", -1) == disco.length()
                && j.optLong("disco_data", -1) == disco.lastModified()) return p;
        return null;
    }

    /** Um passo terminou de salvar: ele vale (e o disco está assim agora). */
    void registrar(String chave, String passo, File disco) throws IOException {
        try {
            JSONObject j = new JSONObject();
            j.put("chave", chave);
            j.put("passo", passo);
            j.put("disco_tamanho", disco.length());
            j.put("disco_data", disco.lastModified());
            try (OutputStream o = new FileOutputStream(info)) {
                o.write(j.toString().getBytes(StandardCharsets.UTF_8));
            }
        } catch (JSONException e) {
            throw new IOException(e);
        }
    }

    /** A máquina saiu depois de hibernar: anota o disco do jeito que ficou. */
    void carimbarDisco(File disco) throws IOException {
        JSONObject j = ler();
        if (j == null) return;
        registrar(j.optString("chave"), j.optString("passo"), disco);
    }

    /** Argumentos do QEMU para continuar do passo salvo. */
    static List<String> argumentos(String passo) {
        List<String> a = new ArrayList<>();
        a.add("-loadvm");
        a.add(tag(passo));
        return a;
    }

    void apagar() {
        //noinspection ResultOfMethodCallIgnored
        info.delete();
    }
}
