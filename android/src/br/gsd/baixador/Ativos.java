package br.gsd.baixador;

import android.content.Context;
import android.content.res.AssetManager;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;

/** Arquivos que vêm dentro do APK (firmware UEFI). */
final class Ativos {

    private Ativos() {
    }

    /** Copia o firmware UEFI para a pasta da VM (uma vez por versão do app) e devolve o caminho. */
    static File firmware(Context c) throws IOException {
        File pasta = new File(VmService.pastaVm(c), "firmware");
        //noinspection ResultOfMethodCallIgnored
        pasta.mkdirs();
        long versao;
        try {
            versao = c.getPackageManager().getPackageInfo(c.getPackageName(), 0).lastUpdateTime;
        } catch (Exception e) {
            versao = 0;
        }
        File marca = new File(pasta, ".versao-" + versao);
        if (!marca.exists()) {
            copiarPasta(c.getAssets(), "qemu", pasta); // firmware UEFI (+ keymaps/, que o QEMU procura ao ligar)
            //noinspection ResultOfMethodCallIgnored
            marca.createNewFile();
        }
        File fw = new File(pasta, "edk2-aarch64-code.fd");
        if (!fw.exists()) throw new IOException("firmware UEFI não veio no APK");
        if (!new File(pasta, "keymaps/en-us").exists()) throw new IOException("mapa de teclado (keymaps/en-us) não veio no APK");
        return fw;
    }

    /** Copia uma pasta dos assets com as subpastas (o AssetManager lista vazio para arquivos). */
    static void copiarPasta(AssetManager am, String origem, File destino) throws IOException {
        //noinspection ResultOfMethodCallIgnored
        destino.mkdirs();
        String[] itens = am.list(origem);
        if (itens == null) return;
        for (String item : itens) {
            String caminho = origem + "/" + item;
            String[] dentro = am.list(caminho);
            if (dentro != null && dentro.length > 0) {
                copiarPasta(am, caminho, new File(destino, item));
            } else {
                copiar(am, caminho, new File(destino, item));
            }
        }
    }

    static void copiar(AssetManager am, String origem, File destino) throws IOException {
        try (InputStream in = am.open(origem); OutputStream out = new FileOutputStream(destino)) {
            byte[] buf = new byte[1 << 16];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        }
    }

    static String ler(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        in.close();
        return out.toString("UTF-8");
    }

    /** Últimas linhas do log do QEMU, para mostrar o erro. */
    static String fimDoLog(File log) {
        return fimDoLog(log, 600);
    }

    static String fimDoLog(File log, int bytes) {
        try (RandomAccessFile f = new RandomAccessFile(log, "r")) {
            long ini = Math.max(0, f.length() - bytes);
            f.seek(ini);
            byte[] b = new byte[(int) (f.length() - ini)];
            f.readFully(b);
            return new String(b, "UTF-8").trim();
        } catch (IOException e) {
            return "";
        }
    }
}
