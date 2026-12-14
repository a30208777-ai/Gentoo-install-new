package br.gsd.baixador;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.AlertDialog;
import android.app.Presentation;
import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.Intent;
import android.hardware.display.DisplayManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.view.Display;
import android.view.View;
import android.view.WindowManager;
import android.webkit.JavascriptInterface;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Toast;

/**
 * Gentoo na TV (API de apresentação do Android: Miracast/Smart View/Transmitir ou HDMI):
 * a TV mostra a tela da máquina e o celular vira o controle (touchpad, teclado e atalhos).
 * Enquanto a TV liga, o celular mostra "Ligando TV controle…".
 */
public class TvActivity extends Activity {

    private final Handler h = new Handler(Looper.getMainLooper());
    private DisplayManager dm;
    private WebView controle;
    private TelaNaTv tv;
    private boolean pediuTransmitir;

    private final DisplayManager.DisplayListener ouvinte = new DisplayManager.DisplayListener() {
        @Override
        public void onDisplayAdded(int id) {
            procurarTv();
        }

        @Override
        public void onDisplayRemoved(int id) {
            if (tv != null && tv.getDisplay().getDisplayId() == id) {
                tv = null;
                Toast.makeText(TvActivity.this, "A TV desconectou", Toast.LENGTH_LONG).show();
                controle.evaluateJavascript("document.getElementById('ligando').classList.add('ativo')", null);
            }
        }

        @Override
        public void onDisplayChanged(int id) {
        }
    };

    @SuppressLint("SetJavaScriptEnabled")
    static WebView webView(Context c) {
        WebView w = new WebView(c);
        WebSettings s = w.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setAllowFileAccess(false);
        return w;
    }

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        dm = (DisplayManager) getSystemService(Context.DISPLAY_SERVICE);
        controle = webView(this);
        controle.setWebViewClient(new TentaDeNovo(controle, PonteTela.url() + "?modo=controle"));
        setContentView(controle);
        controle.loadUrl(PonteTela.url() + "?modo=controle"); // o celular: "Ligando TV controle…" e depois o controle
        dm.registerDisplayListener(ouvinte, h);
        procurarTv();
        if (tv == null) h.postDelayed(this::escolherTv, 600);
    }

    @Override
    protected void onResume() {
        super.onResume();
        procurarTv(); // voltou da tela de transmitir já com a TV conectada
    }

    /** Uma TV (ou monitor HDMI) que aceita apresentação: mostra a tela do Gentoo nela. */
    private void procurarTv() {
        if (tv != null) return;
        Display[] telas = dm.getDisplays(DisplayManager.DISPLAY_CATEGORY_PRESENTATION);
        if (telas.length == 0) return;
        tv = new TelaNaTv(this, telas[0]);
        try {
            tv.show();
        } catch (WindowManager.InvalidDisplayException e) {
            tv = null;
        }
    }

    /** Ainda sem TV: abre a tela do Android de transmitir (Smart View / Transmitir tela). */
    private void escolherTv() {
        if (tv != null || isFinishing() || pediuTransmitir) return;
        pediuTransmitir = true;
        new AlertDialog.Builder(this)
                .setTitle("Conectar na TV")
                .setMessage("Escolha a sua TV na tela de transmitir do Android (Smart View, Transmitir tela, "
                        + "Espelhamento) e volte para cá. Também funciona com cabo HDMI.\n\n"
                        + "Chromecast/Google TV só espelham o celular inteiro: nesses, a tela do Gentoo não vai "
                        + "separada para a TV.")
                .setPositiveButton("Abrir transmitir", (d, w) -> abrirTransmitir())
                .setNegativeButton("Cancelar", (d, w) -> finish())
                .show();
    }

    private void abrirTransmitir() {
        String[] acoes = {"android.settings.CAST_SETTINGS", "android.settings.WIFI_DISPLAY_SETTINGS",
                Settings.ACTION_DISPLAY_SETTINGS};
        for (String a : acoes) {
            try {
                startActivity(new Intent(a));
                return;
            } catch (ActivityNotFoundException ignorado) {
                // tenta a próxima
            }
        }
        Toast.makeText(this, "Abra \"Transmitir\"/\"Smart View\" nas configurações rápidas", Toast.LENGTH_LONG).show();
    }

    /** A TV avisou que já está mostrando a tela: o celular sai do "Ligando TV controle…". */
    void tvPronta() {
        h.post(() -> controle.evaluateJavascript("window.tvPronta&&tvPronta()", null));
    }

    @Override
    protected void onDestroy() {
        dm.unregisterDisplayListener(ouvinte);
        if (tv != null) tv.dismiss();
        h.removeCallbacksAndMessages(null);
        controle.destroy();
        super.onDestroy();
    }

    /** Recarrega a página se ela ainda não subiu (a máquina acabou de ligar). */
    static final class TentaDeNovo extends WebViewClient {
        private final WebView w;
        private final String url;
        private final Handler h = new Handler(Looper.getMainLooper());

        TentaDeNovo(WebView w, String url) {
            this.w = w;
            this.url = url;
        }

        @Override
        public boolean shouldOverrideUrlLoading(WebView v, WebResourceRequest r) {
            return !r.getUrl().toString().startsWith(PonteTela.url());
        }

        @Override
        public void onReceivedError(WebView v, WebResourceRequest r, WebResourceError e) {
            if (r.isForMainFrame()) h.postDelayed(() -> w.loadUrl(url), 1000);
        }
    }

    /** O que aparece na TV: só a tela do Gentoo (página em modo TV). */
    static final class TelaNaTv extends Presentation {
        private final TvActivity atividade;
        private WebView web;

        TelaNaTv(TvActivity a, Display d) {
            super(a, d);
            atividade = a;
        }

        @Override
        protected void onCreate(Bundle b) {
            super.onCreate(b);
            getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            web = webView(getContext());
            web.addJavascriptInterface(new Object() {
                @JavascriptInterface
                public void tvPronta() {
                    atividade.tvPronta();
                }
            }, "Android");
            String url = PonteTela.url() + "?modo=tv";
            web.setWebViewClient(new TentaDeNovo(web, url));
            web.setSystemUiVisibility(View.SYSTEM_UI_FLAG_FULLSCREEN | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION);
            setContentView(web);
            web.loadUrl(url);
        }

        @Override
        protected void onStop() {
            if (web != null) web.destroy();
            super.onStop();
        }
    }
}
