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
     *  O gsd-placa escolhe a placa (a virtio-gpu; a falsa só se não tiver placa nenhuma). Vale no Linux
     *  mod (systemd: o rc-service de lá traduz para systemctl) e no Gentoo (OpenRC). */
    static final String[] LIGAR_AREA_DE_TRABALHO = {
            "",
            "gentoo",
            "doas sh -c '/opt/gsd/gsd-placa decidir;"
                    + " mkdir -p /etc/lightdm/lightdm.conf.d;"
                    + " printf \"[LightDM]\\nlogind-check-graphical=false\\n\""
                    + " >/etc/lightdm/lightdm.conf.d/10-gsd-placa-falsa.conf;"
                    + " rc-service display-manager restart; rc-service gsd-tela restart'",
            "exit",
    };

    private Serie() {
    }

    /** Os protocolos do GSD de novo, quando a tela ficou preta: primeiro o gsd-tela, depois escolhe a
     *  placa (de verdade ou falsa), lightdm sem esperar placa, a área de trabalho e o gsd-vigia. */
    static final String[] PROTOCOLOS_GSD = {
            "",
            "gentoo",
            "doas sh -c 'rc-service gsd-tela restart; /opt/gsd/gsd-placa decidir;"
                    + " mkdir -p /etc/lightdm/lightdm.conf.d;"
                    + " printf \"[LightDM]\\nlogind-check-graphical=false\\n\""
                    + " >/etc/lightdm/lightdm.conf.d/10-gsd-placa-falsa.conf;"
                    + " rc-service display-manager restart; rc-service gsd-vigia restart'",
            "exit",
    };

    /** Comando que responde "GSD-SESSAO=N": N sessões da área de trabalho abertas (LXDE no Linux mod,
     *  XFCE no Gentoo). */
    static final String[] VER_SESSAO = {"", "gentoo",
            "echo GSD-SESSAO=$(pgrep -cx 'lxsession|xfce4-session')", "exit"};

    /** Depois de voltar de um passo salvo: acerta o relógio e troca de terminal e volta (chvt), para a
     *  virtio-gpu desenhar a tela de novo. Responde "GSD-VOLTOU" quando terminou. */
    static String[] voltou(long agoraSegundos) {
        return new String[]{"", "gentoo",
                "doas sh -c 'date -s @" + agoraSegundos + " >/dev/null; chvt 2; sleep 1; chvt 7'; echo GSD-VOLTOU", "exit"};
    }

    /** Quantas sessões da área de trabalho estão abertas (-1 = não deu para saber). */
    static int sessoes(String saida) {
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("GSD-SESSAO=(\\d+)").matcher(saida);
        return m.find() ? Integer.parseInt(m.group(1)) : -1;
    }

    /** Digita as linhas na serial (Enter no fim de cada uma), com uma pausa entre elas. */
    static void digitar(String host, int porta, String[] linhas, long pausaMs) throws IOException {
        executar(host, porta, linhas, pausaMs);
    }

    /** Igual a digitar, e devolve o que a máquina respondeu na serial enquanto isso. */
    static String executar(String host, int porta, String[] linhas, long pausaMs) throws IOException {
        final StringBuffer saida = new StringBuffer();
        try (Socket s = new Socket()) {
            s.connect(new InetSocketAddress(host, porta), 5000);
            InputStream in = s.getInputStream();
            Thread dreno = new Thread(() -> { // lê a resposta (já fica no boot.log) para a serial não travar
                byte[] b = new byte[4096];
                try {
                    int n;
                    while ((n = in.read(b)) >= 0) {
                        if (saida.length() < 65536) saida.append(new String(b, 0, n, StandardCharsets.UTF_8));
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
        return saida.toString();
    }
}
