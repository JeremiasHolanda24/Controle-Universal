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
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.regex.Pattern;
import java.util.concurrent.LinkedBlockingQueue;
import org.json.JSONObject;

/**
 * Controle TV Wi-Fi.
 *
 * Toda a comunicação com a TV roda em UMA thread própria (fila). Para ficar rápido:
 *  - a conexão ADB é aberta uma vez (ao tocar em "Conectar") e reaproveitada;
 *  - teclas pendentes são juntadas num único "input keyevent A B C" (um só processo na TV);
 *  - se a conexão cair, reconecta sozinho e repete o comando uma vez;
 *  - se a TV não responder, falha em ~2,5 s e descarta o que estava na fila.
 */
public class MainActivity extends Activity {

    private static final int PORTA = 5555;
    private static final int TIMEOUT_REDE_MS = 2500;
    private static final int MAX_JUNTAR = 24;
    private static final String TECLA = "input keyevent ";
    private static final String APP = "APP:";   // "APP:<pacote>" = abrir um app
    private static final Pattern PACOTE = Pattern.compile("^[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z0-9_]+)+$");

    private static final int CONECTAR = 0;
    private static final int ENVIAR = 1;

    private static final class Tarefa {
        final int tipo;
        final String ip;
        final String cmd;

        Tarefa(int tipo, String ip, String cmd) {
            this.tipo = tipo;
            this.ip = ip;
            this.cmd = cmd;
        }
    }

    private static final class TvInacessivelException extends Exception {
    }

    private final LinkedBlockingQueue<Tarefa> fila = new LinkedBlockingQueue<>();
    private volatile boolean ativo = true;
    private Thread worker;

    // Só a thread "worker" mexe nestes dois campos.
    private Dadb dadb = null;
    private String ipAtual = "";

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
            public void conectar(String ip) {
                fila.offer(new Tarefa(CONECTAR, ip, ""));
            }

            @JavascriptInterface
            public void enviar(String ip, String comando) {
                fila.offer(new Tarefa(ENVIAR, ip, comando));
            }
        }, "AppPhilco");

        webView.loadUrl("file:///android_asset/index.html");

        worker = new Thread(this::laco, "tv-worker");
        worker.setDaemon(true);
        worker.start();
    }

    // ---------------------------------------------------------------- fila

    private void laco() {
        while (ativo) {
            Tarefa t;
            try {
                t = fila.take();
            } catch (InterruptedException e) {
                return;
            }
            try {
                if (t.tipo == CONECTAR) {
                    conectarETestar(t.ip);
                } else {
                    String erro = enviar(t.ip, juntarTeclas(t));
                    if (erro == null) {
                        js("window.onSent&&window.onSent()");
                    } else {
                        js("window.onAppFail&&window.onAppFail(" + JSONObject.quote(erro) + ")");
                    }
                }
            } catch (TvInacessivelException e) {
                descartarEnvios();
                falha(t, "TV inacessível. Confira o IP, o Wi-Fi e se ela está ligada (não em standby).");
            } catch (Exception e) {
                fecharConexao();
                descartarEnvios();
                String msg = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
                falha(t, "Erro: " + msg);
            }
        }
    }

    /** Junta teclas consecutivas já na fila num único comando (um só processo "input" na TV). */
    private String juntarTeclas(Tarefa primeira) {
        if (!primeira.cmd.startsWith(TECLA)) {
            return primeira.cmd;
        }
        StringBuilder sb = new StringBuilder(primeira.cmd);
        int n = 1;
        while (n < MAX_JUNTAR) {
            Tarefa prox = fila.peek();
            if (prox == null || prox.tipo != ENVIAR || !prox.ip.equals(primeira.ip)
                    || !prox.cmd.startsWith(TECLA)) {
                break;
            }
            fila.poll();
            sb.append(' ').append(prox.cmd.substring(TECLA.length()));
            n++;
        }
        return sb.toString();
    }

    private void descartarEnvios() {
        fila.removeIf(x -> x.tipo == ENVIAR);
    }

    private void falha(Tarefa t, String msg) {
        if (t.tipo == CONECTAR) {
            js("window.onConn&&window.onConn(false," + JSONObject.quote(t.ip) + "," + JSONObject.quote(msg) + ")");
        } else {
            js("window.setStatus&&window.setStatus(" + JSONObject.quote(msg) + ")");
        }
    }

    // ----------------------------------------------------------------- adb

    private void conectarETestar(String ip) throws Exception {
        garantirConexao(ip);
        dadb.shell("echo 1");
        js("window.onConn&&window.onConn(true," + JSONObject.quote(ip) + ",'')");
    }

    /** Devolve null se deu certo, ou a mensagem de erro (só para abrir apps). */
    private String enviar(String ip, String comando) throws Exception {
        try {
            return executar(ip, comando);
        } catch (TvInacessivelException e) {
            throw e;
        } catch (Exception e) {
            // conexão velha/caída: reconecta e tenta uma vez
            fecharConexao();
            return executar(ip, comando);
        }
    }

    private String executar(String ip, String comando) throws Exception {
        garantirConexao(ip);
        if (comando.startsWith(APP)) {
            return abrirApp(comando.substring(APP.length()));
        }
        dadb.shell(comando);
        return null;
    }

    private String saida(String comando) throws Exception {
        return dadb.shell(comando).getAllOutput();
    }

    /** O "am start" imprime o erro mas costuma sair com código 0, então olhamos o texto. */
    private static boolean falhou(String saida) {
        return saida.contains("Error") || saida.contains("unable to resolve")
            || saida.contains("No activities found") || saida.contains("Exception")
            || saida.contains("does not exist") || saida.contains("not found");
    }

    /**
     * Abre um app pelo pacote. Tenta, do mais rápido para o mais compatível:
     * 1) tela inicial de Android TV (LEANBACK); 2) tela inicial comum (LAUNCHER); 3) monkey.
     * Se nada abrir, descobre o motivo (não instalado ou sem tela inicial).
     */
    private String abrirApp(String pacote) throws Exception {
        if (!PACOTE.matcher(pacote).matches()) {
            return "Pacote inválido: " + pacote;
        }
        String main = "am start -a android.intent.action.MAIN -c android.intent.category.";
        if (!falhou(saida(main + "LEANBACK_LAUNCHER -p " + pacote))) {
            return null;
        }
        if (!falhou(saida(main + "LAUNCHER -p " + pacote))) {
            return null;
        }
        if (!falhou(saida("monkey -p " + pacote
                + " -c android.intent.category.LAUNCHER -c android.intent.category.LEANBACK_LAUNCHER 1"))) {
            return null;
        }
        String lista = saida("pm list packages " + pacote);
        if (lista.contains("package:" + pacote)) {
            return "O app " + pacote + " está na TV, mas não tem uma tela inicial que possa ser aberta por aqui.";
        }
        return "O app " + pacote + " não está instalado na TV. Confira o pacote (a versão da TV pode ser outra).";
    }

    private void garantirConexao(String ip) throws Exception {
        if (dadb != null && ip.equals(ipAtual)) {
            return;
        }
        fecharConexao();
        if (!alcancavel(ip)) {
            throw new TvInacessivelException();
        }
        js("window.setStatus&&window.setStatus("
            + JSONObject.quote("Conectando em " + ip + "... aceite o pedido na TV") + ")");
        File priv = new File(getFilesDir(), "adbkey");
        File pub = new File(getFilesDir(), "adbkey.pub");
        if (!priv.exists()) {
            AdbKeyPair.Companion.generate(priv, pub);
        }
        AdbKeyPair keyPair = AdbKeyPair.Companion.read(priv, pub);
        dadb = Dadb.Companion.create(ip, PORTA, keyPair);
        ipAtual = ip;
    }

    private boolean alcancavel(String ip) {
        try (Socket s = new Socket()) {
            s.connect(new InetSocketAddress(ip, PORTA), TIMEOUT_REDE_MS);
            return true;
        } catch (IOException | IllegalArgumentException e) {
            return false;
        }
    }

    private void fecharConexao() {
        if (dadb != null) {
            try {
                dadb.close();
            } catch (Exception ignored) {
            }
            dadb = null;
        }
        ipAtual = "";
    }

    // ------------------------------------------------------------ ponte JS

    private void js(String codigo) {
        runOnUiThread(() -> {
            if (webView != null) {
                webView.evaluateJavascript(codigo, null);
            }
        });
    }

    /** Botão "voltar" do Android: o app decide (fecha sheet, volta ao início) ou sai. */
    @Override
    public void onBackPressed() {
        webView.evaluateJavascript("(window.onBack?window.onBack():false)", valor -> {
            if (!"true".equals(valor)) {
                finish();
            }
        });
    }

    @Override
    protected void onDestroy() {
        ativo = false;
        fila.clear();
        if (worker != null) {
            worker.interrupt();
        }
        // fecha a conexão fora da thread principal
        final Dadb d = dadb;
        if (d != null) {
            new Thread(() -> {
                try {
                    d.close();
                } catch (Exception ignored) {
                }
            }).start();
        }
        super.onDestroy();
    }
}
