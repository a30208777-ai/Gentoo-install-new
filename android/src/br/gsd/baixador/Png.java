package br.gsd.baixador;

import java.io.ByteArrayOutputStream;
import java.util.zip.CRC32;
import java.util.zip.Deflater;

/** PNG RGB a partir de pixels R,G,B,X (só java.util.zip: roda no Android e nos testes). */
final class Png {

    private Png() {
    }

    static byte[] codificar(int largura, int altura, byte[] rgbx) {
        int linha = largura * 3;
        byte[] cru = new byte[(linha + 1) * altura];
        int o = 0, i = 0;
        for (int y = 0; y < altura; y++) {
            cru[o++] = 0; // filtro "nenhum"
            for (int x = 0; x < largura; x++) {
                cru[o++] = rgbx[i];
                cru[o++] = rgbx[i + 1];
                cru[o++] = rgbx[i + 2];
                i += 4;
            }
        }
        Deflater d = new Deflater(1); // rápido: a tela muda o tempo todo
        d.setInput(cru);
        d.finish();
        ByteArrayOutputStream z = new ByteArrayOutputStream(cru.length / 4 + 64);
        byte[] buf = new byte[1 << 16];
        while (!d.finished()) z.write(buf, 0, d.deflate(buf));
        d.end();

        ByteArrayOutputStream png = new ByteArrayOutputStream(z.size() + 64);
        png.write(new byte[]{(byte) 0x89, 'P', 'N', 'G', '\r', '\n', 0x1A, '\n'}, 0, 8);
        byte[] ihdr = new byte[13];
        int32(ihdr, 0, largura);
        int32(ihdr, 4, altura);
        ihdr[8] = 8;  // bits por canal
        ihdr[9] = 2;  // RGB
        bloco(png, "IHDR", ihdr);
        bloco(png, "IDAT", z.toByteArray());
        bloco(png, "IEND", new byte[0]);
        return png.toByteArray();
    }

    private static void bloco(ByteArrayOutputStream out, String tipo, byte[] dados) {
        byte[] t = tipo.getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        byte[] n = new byte[4];
        int32(n, 0, dados.length);
        out.write(n, 0, 4);
        out.write(t, 0, 4);
        out.write(dados, 0, dados.length);
        CRC32 crc = new CRC32();
        crc.update(t);
        crc.update(dados);
        int32(n, 0, (int) crc.getValue());
        out.write(n, 0, 4);
    }

    static void int32(byte[] b, int i, int v) {
        b[i] = (byte) (v >>> 24);
        b[i + 1] = (byte) (v >>> 16);
        b[i + 2] = (byte) (v >>> 8);
        b[i + 3] = (byte) v;
    }
}
