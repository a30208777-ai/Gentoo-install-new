package br.gsd.baixador;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.AlertDialog;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.view.WindowManager;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import java.io.IOException;
import java.util.Locale;

/** Tela do Gentoo: noVNC (dentro do APK) ligado ao QEMU que roda no próprio celular. */
public class VmActivity extends Activity {

    /** Domínio falso: as páginas do noVNC vêm dos assets do APK, nunca da internet. */
    static final String BASE = "http://gsd.local/";
    private final Handler h = new Handler(Looper.getMainLooper());
    private WebView web;

    @SuppressLint("SetJavaScriptEnabled")
    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        getWindow().getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_FULLSCREEN
                | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY);

        web = new WebView(this);
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setAllowFileAccess(false);
        s.setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);
        web.setWebViewClient(new WebViewClient() {
            @Override
            public WebResourceResponse shouldInterceptRequest(WebView v, WebResourceRequest r) {
                String url = r.getUrl().toString();
                if (!url.startsWith(BASE)) return null;
                String caminho = r.getUrl().getPath();
                if (caminho == null || caminho.contains("..")) return null;
                try {
                    return new WebResourceResponse(tipo(caminho), "UTF-8",
                            getAssets().open("novnc" + caminho));
                } catch (IOException e) {
                    return new WebResourceResponse("text/plain", "UTF-8", 404, "Nao encontrado",
                            new java.util.HashMap<>(), new java.io.ByteArrayInputStream(new byte[0]));
                }
            }

            @Override
            public void onPageFinished(WebView v, String url) {
                // o app já está em tela cheia; o botão de tela cheia do noVNC só dava
                // "TypeError: Fullscreen is not supported" no WebView do Android
                v.evaluateJavascript("(function(){var b=document.getElementById('noVNC_fullscreen_button');"
                        + "if(b){b.style.display='none';b.disabled=true;}})();", null);
            }

            @Override
            public boolean shouldOverrideUrlLoading(WebView v, WebResourceRequest r) {
                return !r.getUrl().toString().startsWith(BASE); // não sai do noVNC
            }
        });
        setContentView(web);
        web.loadUrl(String.format(Locale.ROOT,
                "%svnc.html?autoconnect=1&reconnect=1&reconnect_delay=2000&resize=scale"
                        + "&host=127.0.0.1&port=%d&path=&show_dot=1",
                BASE, Maquina.PORTA_WEBSOCKET));
        vigiar();
    }

    static String tipo(String caminho) {
        if (caminho.endsWith(".html")) return "text/html";
        if (caminho.endsWith(".js")) return "text/javascript";
        if (caminho.endsWith(".css")) return "text/css";
        if (caminho.endsWith(".svg")) return "image/svg+xml";
        if (caminho.endsWith(".png")) return "image/png";
        if (caminho.endsWith(".json")) return "application/json";
        if (caminho.endsWith(".ogg")) return "audio/ogg";
        if (caminho.endsWith(".mp3")) return "audio/mpeg";
        return "application/octet-stream";
    }

    /** Se o QEMU parar sozinho (erro ou o Gentoo desligou), avisa e fecha a tela. */
    private void vigiar() {
        h.postDelayed(new Runnable() {
            int semProcesso = 0;

            @Override
            public void run() {
                if (isFinishing()) return;
                if (VmService.rodando()) {
                    semProcesso = 0;
                } else if (++semProcesso >= 5) { // dá ~5 s para o QEMU subir
                    String erro = VmService.ultimoErro();
                    new AlertDialog.Builder(VmActivity.this)
                            .setTitle(erro.isEmpty() ? "Gentoo desligado" : "Erro na máquina virtual")
                            .setMessage(erro.isEmpty() ? "A máquina virtual foi desligada." : erro)
                            .setPositiveButton("OK", (d, w) -> finish())
                            .setCancelable(false)
                            .show();
                    return;
                }
                h.postDelayed(this, 1000);
            }
        }, 1000);
    }

    @Override
    public void onBackPressed() {
        new AlertDialog.Builder(this)
                .setTitle("Sair da tela do Gentoo")
                .setMessage("Desligar a máquina virtual? (o que não foi salvo dentro do Gentoo se perde)")
                .setPositiveButton("Desligar", (d, w) -> {
                    VmService.desligar();
                    finish();
                })
                .setNeutralButton("Deixar ligada", (d, w) -> finish())
                .setNegativeButton("Voltar", null)
                .show();
    }

    @Override
    protected void onDestroy() {
        h.removeCallbacksAndMessages(null);
        web.destroy();
        super.onDestroy();
    }
}
