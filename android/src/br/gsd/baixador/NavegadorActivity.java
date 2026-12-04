package br.gsd.baixador;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.AlertDialog;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.WindowManager;
import android.webkit.CookieManager;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Toast;

/**
 * Navegador interno só para o GitHub: login (os cookies ficam guardados) e a tela do Gentoo
 * na porta privada do Codespace (https://NOME-8090.app.github.dev), que exige esse login.
 */
public class NavegadorActivity extends Activity {

    public static final String EXTRA_URL = "url";
    public static final String EXTRA_TELA = "tela"; // true: é a tela do Gentoo (tenta de novo sozinho)
    private final Handler h = new Handler(Looper.getMainLooper());
    private WebView web;
    private boolean tela;

    static boolean permitido(Uri u) {
        return GitHubCliente.urlPermitida(u.toString());
    }

    @SuppressLint("SetJavaScriptEnabled")
    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        String url = getIntent().getStringExtra(EXTRA_URL);
        tela = getIntent().getBooleanExtra(EXTRA_TELA, false);
        if (url == null || !permitido(Uri.parse(url))) {
            finish();
            return;
        }
        if (tela) getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        web = new WebView(this);
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setAllowFileAccess(false);
        CookieManager.getInstance().setAcceptCookie(true);
        CookieManager.getInstance().setAcceptThirdPartyCookies(web, true);
        web.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView v, WebResourceRequest r) {
                if (permitido(r.getUrl())) return false;
                Toast.makeText(NavegadorActivity.this, "Fora do GitHub: bloqueado", Toast.LENGTH_SHORT).show();
                return true;
            }

            @Override
            public void onReceivedHttpError(WebView v, WebResourceRequest r, WebResourceResponse resp) {
                // 502/503: o start.py ainda não subiu (1ª vez baixa a ISO de 2,8 GB) — tenta de novo
                if (tela && r.isForMainFrame() && resp.getStatusCode() >= 500) tentarDeNovo();
            }

            @Override
            public void onReceivedError(WebView v, WebResourceRequest r, WebResourceError e) {
                if (tela && r.isForMainFrame()) tentarDeNovo();
            }

            @Override
            public void onPageFinished(WebView v, String u) {
                CookieManager.getInstance().flush(); // guarda o login do GitHub
            }
        });
        setContentView(web);
        web.loadUrl(url);
        if (tela) {
            Toast.makeText(this, "Se pedir, entre no GitHub (só na primeira vez).", Toast.LENGTH_LONG).show();
        }
    }

    private void tentarDeNovo() {
        h.removeCallbacksAndMessages(null);
        Toast.makeText(this, "O Gentoo ainda está ligando no Codespace... tentando de novo", Toast.LENGTH_SHORT).show();
        h.postDelayed(() -> {
            if (!isFinishing()) web.reload();
        }, 10_000);
    }

    @Override
    public void onBackPressed() {
        if (!tela && web != null && web.canGoBack()) {
            web.goBack();
            return;
        }
        if (tela) {
            new AlertDialog.Builder(this)
                    .setTitle("Sair da tela")
                    .setMessage("O Codespace continua ligado (gastando a cota) até você desligar no app "
                            + "ou ele dormir sozinho depois de um tempo parado.")
                    .setPositiveButton("Sair", (d, w) -> finish())
                    .setNegativeButton("Voltar", null)
                    .show();
            return;
        }
        super.onBackPressed();
    }

    @Override
    protected void onDestroy() {
        h.removeCallbacksAndMessages(null);
        if (web != null) web.destroy();
        super.onDestroy();
    }
}
