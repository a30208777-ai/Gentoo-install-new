package br.gsd.baixador;

import java.io.File;
import java.io.FileOutputStream;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import org.json.JSONException;
import org.json.JSONObject;

/**
 * Inicialização salva: o estado INTEIRO da máquina já ligada (memória, processador emulado e
 * dispositivos), gravado pelo próprio QEMU (QMP "migrate" para um arquivo), como uma hibernação.
 * Da próxima vez o app continua dali ("-incoming file:") em segundos, sem os 15-20 minutos de boot.
 *
 * Só vale para a MESMA máquina: mesma ISO, mesma memória, mesmos núcleos, mesmo QEMU (versão do
 * app) e o disco exatamente como estava. Se algo mudou (ex.: o Gentoo foi instalado no disco),
 * o estado é ignorado e apagado, e a máquina liga do jeito normal.
 */
final class Estado {

    /** Disco "em branco": o live nunca montou nada nele (só aí é seguro salvar). */
    static final long DISCO_VAZIO = 1024 * 1024;

    final File bin;   // memória + processador + dispositivos
    final File info;  // de qual máquina é (para saber se ainda serve)

    Estado(File pasta) {
        this.bin = new File(pasta, "estado.bin");
        this.info = new File(pasta, "estado.json");
    }

    /** Identidade da máquina: se qualquer coisa mudar, o estado salvo não serve mais. */
    static String chave(File iso, File disco, long mem, int cpus, long versaoApp) {
        try {
            JSONObject j = new JSONObject();
            j.put("iso", iso == null ? "" : iso.getPath());
            j.put("iso_tamanho", iso == null ? 0 : iso.length());
            j.put("iso_data", iso == null ? 0 : iso.lastModified());
            j.put("disco_tamanho", disco.length());
            j.put("mem", mem);
            j.put("cpus", cpus);
            j.put("app", versaoApp);
            return j.toString();
        } catch (JSONException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Dá para salvar agora? Só com a ISO (live) e o disco ainda em branco. */
    static boolean podeSalvar(File iso, File disco) {
        return iso != null && disco.exists() && disco.length() < DISCO_VAZIO;
    }

    boolean existe() {
        return bin.isFile() && info.isFile();
    }

    boolean serve(String chave) {
        if (!existe()) return false;
        try (FileInputStream in = new FileInputStream(info)) {
            return chave.equals(new String(ServidorBytes.ler(in), StandardCharsets.UTF_8));
        } catch (IOException e) {
            return false;
        }
    }

    /** Argumentos do QEMU para continuar do estado salvo. */
    List<String> argumentos() {
        List<String> a = new ArrayList<>();
        a.add("-incoming");
        a.add("file:" + bin.getPath());
        return a;
    }

    File temporario() {
        return new File(bin.getPath() + ".novo");
    }

    /** O QEMU terminou de gravar no temporário: vira o estado valendo. */
    void confirmar(String chave) throws IOException {
        File tmp = temporario();
        if (!tmp.renameTo(bin)) throw new IOException("não consegui guardar o estado");
        try (OutputStream o = new FileOutputStream(info)) {
            o.write(chave.getBytes(StandardCharsets.UTF_8));
        }
    }

    void apagar() {
        //noinspection ResultOfMethodCallIgnored
        info.delete();
        //noinspection ResultOfMethodCallIgnored
        bin.delete();
        //noinspection ResultOfMethodCallIgnored
        temporario().delete();
    }
}
