package com.controle.philco;

import android.app.Activity;
import android.os.Bundle;
import android.view.View;
import android.webkit.JavascriptInterface;
import android.webkit.WebSettings;
import android.webkit.WebView;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;

public class MainActivity extends Activity {
    private Socket socket;
    private OutputStream out;
    private InputStream in;
    private String lastIp = "";

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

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
                        if (socket == null || socket.isClosed() || !ip.equals(lastIp)) {
                            if (socket != null) try { socket.close(); } catch (Exception ignored) {}
                            socket = new Socket(ip, 5555);
                            out = socket.getOutputStream();
                            in = socket.getInputStream();
                            lastIp = ip;

                            // Envia pacote inicial CNXN do protocolo ADB
                            enviarPacote(0x4e584e43, 0x01000000, 4096, "host::\0".getBytes(StandardCharsets.UTF_8));
                            lerResposta();
                        }

                        // Abre canal shell e executa o comando na TV
                        byte[] cmdBytes = ("shell:" + comando + "\0").getBytes(StandardCharsets.UTF_8);
                        enviarPacote(0x4e45504f, 1, 0, cmdBytes);
                        lerResposta();
                    } catch (Exception e) {
                        socket = null;
                        e.printStackTrace();
                    }
                }).start();
            }
        }, "AppPhilco");

        webView.loadUrl("file:///android_asset/index.html");
    }

    private void enviarPacote(int cmd, int arg0, int arg1, byte[] data) throws Exception {
        int len = (data != null) ? data.length : 0;
        int crc = 0;
        if (data != null) {
            for (byte b : data) crc += (b & 0xFF);
        }
        ByteBuffer buf = ByteBuffer.allocate(24 + len).order(ByteOrder.LITTLE_ENDIAN);
        buf.putInt(cmd);
        buf.putInt(arg0);
        buf.putInt(arg1);
        buf.putInt(len);
        buf.putInt(crc);
        buf.putInt(cmd ^ 0xFFFFFFFF);
        if (data != null) buf.put(data);
        out.write(buf.array());
        out.flush();
    }

    private void lerResposta() throws Exception {
        byte[] header = new byte[24];
        int read = 0;
        while (read < 24) {
            int r = in.read(header, read, 24 - read);
            if (r < 0) break;
            read += r;
        }
        int len = ByteBuffer.wrap(header, 12, 4).order(ByteOrder.LITTLE_ENDIAN).getInt();
        if (len > 0) {
            byte[] payload = new byte[len];
            int pRead = 0;
            while (pRead < len) {
                int r = in.read(payload, pRead, len - pRead);
                if (r < 0) break;
                pRead += r;
            }
        }
    }
}
