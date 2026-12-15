package br.gsd.baixador;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.AlertDialog;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.view.WindowManager;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

/** Tela do Gentoo: a página do visualizador próprio (PonteTela) em http://127.0.0.1:8090/. */
public class VmActivity extends Activity {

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
        web.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView v, WebResourceRequest r) {
                return !r.getUrl().toString().startsWith(PonteTela.url()); // não sai da tela
            }

            @Override
            public void onReceivedError(WebView v, WebResourceRequest r, WebResourceError e) {
                // a página ainda não subiu (a máquina acabou de ligar): tenta de novo
                if (r.isForMainFrame()) h.postDelayed(() -> {
                    if (!isFinishing()) web.loadUrl(PonteTela.url());
                }, 1000);
            }
        });
        setContentView(web);
        h.postDelayed(() -> web.loadUrl(PonteTela.url()), 500);
        vigiar();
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
                .setMessage("Desligar a máquina virtual? O app salva a máquina inteira antes e, da próxima vez, ela continua daqui.")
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
