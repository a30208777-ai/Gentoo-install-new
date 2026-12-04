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

/** Arquivos que vêm dentro do APK (firmware UEFI, noVNC). */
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
        String[] arquivos = c.getAssets().list("qemu");
        if (!marca.exists() && arquivos != null) {
            for (String a : arquivos) copiar(c.getAssets(), "qemu/" + a, new File(pasta, a));
            //noinspection ResultOfMethodCallIgnored
            marca.createNewFile();
        }
        File fw = new File(pasta, "edk2-aarch64-code.fd");
        if (!fw.exists()) throw new IOException("firmware UEFI não veio no APK");
        return fw;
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
        try (RandomAccessFile f = new RandomAccessFile(log, "r")) {
            long ini = Math.max(0, f.length() - 600);
            f.seek(ini);
            byte[] b = new byte[(int) (f.length() - ini)];
            f.readFully(b);
            return new String(b, "UTF-8").trim();
        } catch (IOException e) {
            return "";
        }
    }
}
