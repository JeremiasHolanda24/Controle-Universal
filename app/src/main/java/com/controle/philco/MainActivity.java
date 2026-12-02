package com.controle.philco;

import android.app.Activity;
import android.os.Bundle;
import android.view.View;
import android.webkit.JavascriptInterface;
import android.webkit.WebSettings;
import android.webkit.WebView;
import dadb.AdbKeyPair;
import dadb.Dadb;
import java.io.File;

public class MainActivity extends Activity {
    private Dadb dadb = null;
    private String lastIp = "";
    private WebView webView;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        getWindow().getDecorView().setSystemUiVisibility(
            View.SYSTEM_UI_FLAG_FULLSCREEN |
            View.SYSTEM_UI_FLAG_HIDE_NAVIGATION |
            View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
        );

        webView = new WebView(this);
        setContentView(webView);

        WebSettings settings = webView.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);

        webView.addJavascriptInterface(new Object() {
            @JavascriptInterface
            public void enviar(String ip, String comando) {
                new Thread(() -> {
                    try {
                        if (dadb == null || !ip.equals(lastIp)) {
                            atualizarStatus("Conectando em " + ip + "... (Olhe a TV)");
                            File priv = new File(getFilesDir(), "adbkey");
                            File pub = new File(getFilesDir(), "adbkey.pub");
                            if (!priv.exists()) {
                                AdbKeyPair.Companion.generate(priv, pub);
                            }
                            AdbKeyPair keyPair = AdbKeyPair.Companion.read(priv, pub);
                            dadb = Dadb.Companion.create(ip, 5555, keyPair);
                            lastIp = ip;
                        }
                        dadb.shell(comando);
                        atualizarStatus("OK: " + comando);
                    } catch (Exception e) {
                        dadb = null;
                        String msg = e.getMessage() != null ? e.getMessage() : e.toString();
                        atualizarStatus("Erro: " + msg);
                    }
                }).start();
            }
        }, "AppPhilco");

        webView.loadUrl("file:///android_asset/index.html");
    }

    private void atualizarStatus(String texto) {
        String seguro = texto.replace("'", "\\'").replace("\n", " ");
        runOnUiThread(() -> webView.evaluateJavascript("document.getElementById('st').innerText='" + seguro + "';", null));
    }
}
