package br.gsd.baixador;

import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;

import org.json.JSONException;
import org.json.JSONObject;

/**
 * Vigia a versão NORMAL da tela (o /opt/gsd dentro do Gentoo). Se ela parar de responder, troca
 * na hora para a de RECUPERAÇÃO (o print do QEMU) e explica o que aconteceu; quando volta, volta.
 * O mesmo do Vigia do start.py.
 */
final class Vigia {

    static final int FALHAS_PARA_TROCAR = 3;

    final int porta;              // porta do celular que o QEMU repassa para a 8090 do Gentoo
    volatile String modo = "iniciando"; // iniciando | normal | recuperacao
    volatile String placa;        // "real" ou "falsa" (o /opt diz)
    volatile String aviso = "";
    volatile int avisoId;
    private int falhas;
    volatile boolean ligado = true;

    Vigia(int porta) {
        this.porta = porta;
    }

    void checar() {
        boolean ok = false;
        try {
            HttpURLConnection h = (HttpURLConnection) new URL("http://127.0.0.1:" + porta + "/estado").openConnection();
            h.setConnectTimeout(1500);
            h.setReadTimeout(1500);
            if (h.getResponseCode() == 200) {
                JSONObject e = new JSONObject(new String(ServidorBytes.ler(h.getInputStream()), StandardCharsets.UTF_8));
                ok = e.optBoolean("vivo") && e.optInt("largura") > 0;
                if (e.has("placa")) placa = e.optString("placa");
            }
            h.disconnect();
        } catch (IOException | JSONException e) {
            ok = false;
        }
        registrar(ok);
    }

    synchronized void registrar(boolean ok) {
        if (ok) {
            falhas = 0;
            if ("recuperacao".equals(modo)) {
                avisar("O /opt voltou a responder: de volta para a versão normal. Os apps pausados foram retomados.");
            }
            modo = "normal";
            return;
        }
        falhas++;
        if ("normal".equals(modo) && falhas >= FALHAS_PARA_TROCAR) {
            modo = "recuperacao";
            String parte = "falsa".equals(placa) ? " nem a placa de vídeo falsa" : "";
            avisar("O /opt não está mais respondendo" + parte + ", então foi mudado para a versão de recuperação. "
                    + "Os apps continuam; os que estavam pesando no processador foram pausados.");
        }
    }

    private void avisar(String texto) {
        aviso = texto;
        avisoId++;
    }

    void rodar() {
        while (ligado) {
            checar();
            try {
                Thread.sleep(1000);
            } catch (InterruptedException e) {
                return;
            }
        }
    }

    /** Campos que entram no /estado da página (sem as chaves de fora). */
    synchronized String estadoJson() {
        return estadoJson(false);
    }

    /** @param placaAtiva a virtio-gpu já mostra o Linux: o print do QEMU vem dela (mais rápido e
     *                    sem gastar o processador do Gentoo), então a página fica no print do QEMU */
    synchronized String estadoJson(boolean placaAtiva) {
        return "\"modo\":" + JSONObject.quote(modo)
                + ",\"fonte\":" + JSONObject.quote("normal".equals(modo) && !placaAtiva ? "g" : "")
                + ",\"tela\":" + JSONObject.quote(placaAtiva ? "placa" : "normal".equals(modo) ? "opt" : "print")
                + ",\"placa\":" + (placa == null ? "null" : JSONObject.quote(placa))
                + ",\"aviso\":" + JSONObject.quote(aviso) + ",\"aviso_id\":" + avisoId;
    }
}
