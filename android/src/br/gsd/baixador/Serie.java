package br.gsd.baixador;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;

/**
 * A porta serial da máquina (o console de texto do Gentoo, ttyAMA0): o app entra como "gentoo" e
 * digita comandos por ela, sem mexer na tela. Tudo o que a máquina escreve vai também para o boot.log.
 */
final class Serie {

    /** Liga a área de trabalho quando ela não ligou sozinha: os mesmos comandos que se digita à mão.
     *  Só usa a placa falsa se o Gentoo não achou placa de vídeo nenhuma (/dev/dri/card0). */
    static final String[] LIGAR_AREA_DE_TRABALHO = {
            "",
            "gentoo",
            "doas sh -c '[ -e /dev/dri/card0 ] || /opt/gsd/gsd-placa falsa;"
                    + " mkdir -p /etc/lightdm/lightdm.conf.d;"
                    + " printf \"[LightDM]\\nlogind-check-graphical=false\\n\""
                    + " >/etc/lightdm/lightdm.conf.d/10-gsd-placa-falsa.conf;"
                    + " rc-service display-manager restart; rc-service gsd-tela restart'",
            "exit",
    };

    private Serie() {
    }

    /** Digita as linhas na serial (Enter no fim de cada uma), com uma pausa entre elas. */
    static void digitar(String host, int porta, String[] linhas, long pausaMs) throws IOException {
        try (Socket s = new Socket()) {
            s.connect(new InetSocketAddress(host, porta), 5000);
            InputStream in = s.getInputStream();
            Thread dreno = new Thread(() -> { // lê a resposta (já fica no boot.log) para a serial não travar
                byte[] b = new byte[4096];
                try {
                    while (in.read(b) >= 0) {
                        // nada
                    }
                } catch (IOException ignorado) {
                }
            }, "serie-dreno");
            dreno.setDaemon(true);
            dreno.start();
            OutputStream out = s.getOutputStream();
            for (String l : linhas) {
                out.write((l + "\r").getBytes(StandardCharsets.UTF_8));
                out.flush();
                try {
                    Thread.sleep(pausaMs);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IOException(e);
                }
            }
        }
    }
}
