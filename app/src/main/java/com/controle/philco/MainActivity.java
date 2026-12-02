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
import java.net.ConnectException;
import java.net.SocketTimeoutException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.json.JSONObject;

public class MainActivity extends Activity {
    private Dadb dadb = null;
    private String lastIp = "";
    private WebView webView;
    private final ExecutorService executor = Executors.newSingleThreadExecutor();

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
                executor.execute(() -> {
                    try {
                        if (dadb == null || !ip.equals(lastIp)) {
                            fecharConexao();
                            atualizarStatus("Conectando em " + ip + "... (Olhe a TV)");
                            File priv = new File(getFilesDir(), "adbkey");
                            File pub = new File(getFilesDir(), "adbkey.pub");
                            if (!priv.exists()) {
                                AdbKeyPair.Companion.generate(priv, pub);
                            }
                            AdbKeyPair keyPair = AdbKeyPair.Companion.read(priv, pub);
                            dadb = Dadb.Companion.create(ip, 5555, keyPair, 3000, 3000);
                            lastIp = ip;
                        }
                        dadb.shell(comando);
                        atualizarStatus("OK: " + comando);
                    } catch (ConnectException | SocketTimeoutException e) {
                        fecharConexao();
                        atualizarStatus("TV inacessível ou em standby (ligue pelo controle físico)");
                    } catch (Exception e) {
                        fecharConexao();
                        String msg = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
                        atualizarStatus("Erro: " + msg);
                    }
                });
            }
        }, "AppPhilco");

        webView.loadUrl("file:///android_asset/index.html");
    }

    private void fecharConexao() {
        if (dadb != null) {
            try {
                dadb.close();
            } catch (Exception ignored) {}
            dadb = null;
        }
    }

    private void atualizarStatus(String texto) {
        String jsonSafe = JSONObject.quote(texto);
        runOnUiThread(() -> {
            if (webView != null) {
                webView.evaluateJavascript("document.getElementById('st').innerText=" + jsonSafe + ";", null);
            }
        });
    }

    @Override
    protected void onDestroy() {
        executor.shutdownNow();
        fecharConexao();
        super.onDestroy();
    }
}
