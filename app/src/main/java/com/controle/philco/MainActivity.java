package com.controle.philco;

import android.os.Bundle;
import android.view.View;
import android.webkit.JavascriptInterface;
import android.webkit.WebSettings;
import android.webkit.WebView;
import androidx.appcompat.app.AppCompatActivity;
import dadb.AdbKeyPair;
import dadb.Dadb;
import java.io.File;

public class MainActivity extends AppCompatActivity {
    private Dadb dadbConnection = null;
    private String lastIp = "";

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        // Ativa modo tela cheia imersivo no Android
        getWindow().getDecorView().setSystemUiVisibility(
            View.SYSTEM_UI_FLAG_FULLSCREEN |
            View.SYSTEM_UI_FLAG_HIDE_NAVIGATION |
            View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
        );

        WebView webView = new WebView(this);
        setContentView(webView);

        WebSettings settings = webView.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);

        webView.addJavascriptInterface(new Object() {
            @JavascriptInterface
            public void enviar(String ip, String comando) {
                new Thread(() -> {
                    try {
                        if (dadbConnection == null || !ip.equals(lastIp)) {
                            File priv = new File(getFilesDir(), "adbkey");
                            File pub = new File(getFilesDir(), "adbkey.pub");
                            if (!priv.exists()) {
                                AdbKeyPair.Companion.generate(priv, pub);
                            }
                            AdbKeyPair keyPair = AdbKeyPair.Companion.read(priv, pub);
                            dadbConnection = Dadb.Companion.create(ip, 5555, keyPair);
                            lastIp = ip;
                        }
                        dadbConnection.shell(comando);
                    } catch (Exception e) {
                        dadbConnection = null;
                        e.printStackTrace();
                    }
                }).start();
            }
        }, "AppPhilco");

        webView.loadUrl("file:///android_asset/index.html");
    }
}
