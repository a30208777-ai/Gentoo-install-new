package br.gsd.baixador;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** Uma página conectada por WebSocket: recebe, sem pedir, só as regiões que mudaram. */
final class ClienteTela {

    final List<int[]> dano = new ArrayList<>();
    volatile boolean tudo = true;     // a primeira mensagem é a tela inteira
    volatile boolean fechado;
    private final TelaVnc tela;
    private final OutputStream out;
    private long ultimoInteiro;

    ClienteTela(TelaVnc tela, OutputStream out) {
        this.tela = tela;
        this.out = out;
    }

    synchronized void enviar(int opcode, byte[] dados) throws IOException {
        out.write(PonteTela.quadroWs(opcode, dados));
        out.flush();
    }

    /** Laço de envio: espera mudança (ou 1 s) e manda; nunca fica parado sem mandar nada. */
    void empurrar() {
        try {
            while (!fechado) {
                List<int[]> rets;
                List<byte[]> pixels = new ArrayList<>();
                int W, H;
                long q;
                synchronized (tela.trava) {
                    long ate = System.currentTimeMillis() + PonteTela.TICK_MS;
                    while (dano.isEmpty() && !tudo && !fechado && tela.vivo) {
                        long falta = ate - System.currentTimeMillis();
                        if (falta <= 0) break;
                        tela.trava.wait(falta);
                    }
                    if (fechado || !tela.vivo) break;
                    W = tela.largura;
                    H = tela.altura;
                    q = tela.quadro;
                    long agora = System.currentTimeMillis();
                    boolean inteiro = tudo || (agora - ultimoInteiro > PonteTela.INTEIRO_MS && dano.isEmpty());
                    rets = inteiro ? new ArrayList<>(Collections.singletonList(new int[]{0, 0, W, H}))
                            : PonteTela.planejar(dano, W, H, tela.focoX, tela.focoY);
                    dano.clear();
                    tudo = false;
                    if (inteiro) ultimoInteiro = agora;
                    for (int[] r : rets) pixels.add(tela.recorte(r[0], r[1], r[2], r[3]));
                }
                if (rets.isEmpty()) { // nada mudou em 1 s: "tique" (conta como quadro)
                    enviar(0x2, ByteBuffer.allocate(5).put((byte) 3).putInt((int) q).array());
                    continue;
                }
                for (int i = 0; i < rets.size(); i++) {
                    int[] r = rets.get(i);
                    byte[] cab = ByteBuffer.allocate(18).put((byte) 1).put((byte) (i == rets.size() - 1 ? 1 : 0))
                            .putShort((short) r[0]).putShort((short) r[1]).putShort((short) r[2]).putShort((short) r[3])
                            .putShort((short) W).putShort((short) H).putInt((int) q).array();
                    enviar(0x2, PonteTela.juntar(cab, Png.codificar(r[2], r[3], pixels.get(i))));
                }
            }
        } catch (IOException | InterruptedException e) {
            // a página fechou
        } finally {
            fechado = true;
        }
    }
}
