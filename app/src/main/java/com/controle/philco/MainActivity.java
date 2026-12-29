package com.controle.philco;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.os.Bundle;
import android.view.KeyEvent;
import android.view.View;
import android.webkit.JavascriptInterface;
import android.webkit.WebSettings;
import android.webkit.WebView;
import dadb.AdbKeyPair;
import dadb.Dadb;
import java.io.File;
import java.io.IOException;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.InterfaceAddress;
import java.net.NetworkInterface;
import java.net.Socket;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ExecutorCompletionService;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Controle TV Wi-Fi.
 *
 * Toda a comunicação com a TV roda em UMA thread própria (fila). Para ficar rápido:
 *  - a conexão ADB é aberta uma vez (ao tocar em "Conectar") e reaproveitada;
 *  - teclas pendentes são juntadas num único "input keyevent A B C" (um só processo na TV);
 *  - se a conexão cair, reconecta sozinho e repete o comando uma vez;
 *  - se a TV não responder, falha em ~2,5 s e descarta o que estava na fila.
 *
 * A busca de TVs na rede roda em threads à parte e não atrapalha os comandos.
 */
public class MainActivity extends Activity {

    private static final int PORTA = 5555;
    private static final int TIMEOUT_REDE_MS = 2500;
    private static final int TIMEOUT_BUSCA_MS = 600;
    private static final int MAX_JUNTAR = 24;
    private static final int MAX_TEXTO = 300;
    private static final String TECLA = "input keyevent ";
    private static final String APP = "APP:";     // "APP:<pacote>" = abrir um app
    private static final String TEXTO = "TEXT:";  // "TEXT:<texto>" = digitar na TV
    private static final Pattern PACOTE = Pattern.compile("^[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z0-9_]+)+$");
    private static final Pattern LINHA_COMPONENTE =
        Pattern.compile("^\\s*([A-Za-z][A-Za-z0-9_]*(?:\\.[A-Za-z0-9_]+)+)/\\S+\\s*$");
    private static final Pattern LINHA_PACOTE =
        Pattern.compile("^package:([A-Za-z][A-Za-z0-9_]*(?:\\.[A-Za-z0-9_]+)+)\\s*$");

    private static final int CONECTAR = 0;
    private static final int ENVIAR = 1;
    private static final int LISTAR = 2;
    private static final int DIAG = 3;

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

    /** A TV não foi alcançada; a mensagem já diz o motivo provável, em português simples. */
    private static final class TvInacessivelException extends Exception {
        TvInacessivelException(String mensagem) {
            super(mensagem);
        }
    }

    static final String MSG_SEM_WIFI =
        "Erro: o celular está sem Wi-Fi. Conecte na mesma rede da TV e tente de novo.";
    static final String MSG_ADB_DESLIGADO =
        "Erro: a TV está na rede, mas a depuração por Wi-Fi está desligada. "
        + "Ative em Configurações > Opções do desenvolvedor > Depuração USB/ADB.";
    static final String MSG_NAO_ACHEI =
        "Erro: não achei a TV nesse IP. Confira se o IP está certo, se o celular está na "
        + "mesma rede Wi-Fi e se a TV está ligada (não em standby).";
    static final String MSG_NAO_AUTORIZOU =
        "Erro: a TV não autorizou este celular. Olhe a tela da TV, toque em Permitir "
        + "(marque \"Sempre permitir\") e tente de novo.";

    /** Traduz uma falha de rede ao abrir a porta ADB para uma mensagem que explica o que fazer. */
    static String motivoSemConexao(Throwable e) {
        String m = e.getMessage() == null ? "" : e.getMessage().toLowerCase(java.util.Locale.ROOT);
        if (e instanceof java.net.ConnectException && m.contains("refused")) {
            return MSG_ADB_DESLIGADO;
        }
        if (m.contains("network is unreachable") || m.contains("enetunreach")) {
            return MSG_SEM_WIFI;
        }
        return MSG_NAO_ACHEI;
    }

    /** Falha depois de conectar: normalmente é a TV esperando (ou negando) a autorização. */
    static String motivoDepoisDeConectar(Throwable e) {
        String m = e.getMessage() == null ? "" : e.getMessage().toLowerCase(java.util.Locale.ROOT);
        if (m.contains("auth") || m.contains("closed") || m.contains("reset")
                || m.contains("broken pipe") || m.contains("timed out") || m.contains("eof")) {
            return MSG_NAO_AUTORIZOU;
        }
        return "Erro: " + (e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName());
    }

    private final LinkedBlockingQueue<Tarefa> fila = new LinkedBlockingQueue<>();
    private volatile boolean ativo = true;
    private Thread worker;

    // Só a thread "worker" mexe nestes dois campos.
    private Dadb dadb = null;
    private String ipAtual = "";

    // Teclas de volume do celular -> TV (ligado pela página enquanto o controle está aberto).
    private volatile boolean volumeTv = false;
    private volatile String volumeIp = "";

    private final AtomicBoolean buscando = new AtomicBoolean(false);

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

            @JavascriptInterface
            public void listarApps(String ip) {
                fila.offer(new Tarefa(LISTAR, ip, ""));
            }

            @JavascriptInterface
            public void diagnostico(String ip) {
                fila.offer(new Tarefa(DIAG, ip, ""));
            }

            @JavascriptInterface
            public void copiar(String texto) {
                runOnUiThread(() -> {
                    try {
                        ClipboardManager cm =
                            (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
                        cm.setPrimaryClip(ClipData.newPlainText("diagnostico", texto));
                    } catch (RuntimeException ignorar) {
                        // sem área de transferência: o texto continua selecionável na tela
                    }
                });
            }

            @JavascriptInterface
            public void buscar() {
                buscarTvs();
            }

            @JavascriptInterface
            public void volumeTv(boolean ativar, String ip) {
                volumeIp = ip == null ? "" : ip;
                volumeTv = ativar;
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
                } else if (t.tipo == LISTAR) {
                    listarApps(t.ip);
                } else if (t.tipo == DIAG) {
                    diagnosticar(t.ip);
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
                falha(t, e.getMessage());
            } catch (Exception e) {
                fecharConexao();
                descartarEnvios();
                falha(t, motivoDepoisDeConectar(e));
            }
        }
    }

    /** Junta teclas consecutivas já na fila num único comando (um só processo "input" na TV). */
    private String juntarTeclas(Tarefa primeira) {
        // "--longpress" vale para todas as teclas do mesmo comando: nunca junta com outras
        if (!primeira.cmd.startsWith(TECLA) || primeira.cmd.contains("--")) {
            return primeira.cmd;
        }
        StringBuilder sb = new StringBuilder(primeira.cmd);
        int n = 1;
        while (n < MAX_JUNTAR) {
            Tarefa prox = fila.peek();
            if (prox == null || prox.tipo != ENVIAR || !prox.ip.equals(primeira.ip)
                    || !prox.cmd.startsWith(TECLA) || prox.cmd.contains("--")) {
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
        String q = JSONObject.quote(msg);
        if (t.tipo == CONECTAR) {
            js("window.onConn&&window.onConn(false," + JSONObject.quote(t.ip) + "," + q + ")");
        } else if (t.tipo == LISTAR) {
            js("window.onAppsFail&&window.onAppsFail(" + q + ")");
        } else if (t.tipo == DIAG) {
            js("window.onDiag&&window.onDiag(" + JSONObject.quote("ERRO: " + msg) + ")");
        } else {
            js("window.setStatus&&window.setStatus(" + q + ")");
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
        if (comando.startsWith(TEXTO)) {
            String c = comandoTexto(comando.substring(TEXTO.length()));
            if (c != null) {
                dadb.shell(c);
            }
            return null;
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

    /**
     * "input text" só aceita ASCII: ignora o resto, troca espaço por %s e protege as aspas.
     * Devolve null se não sobrar nada para digitar.
     */
    static String comandoTexto(String texto) {
        StringBuilder sb = new StringBuilder("input text '");
        int n = 0;
        for (int i = 0; i < texto.length() && n < MAX_TEXTO; i++) {
            char c = texto.charAt(i);
            if (c < 32 || c > 126) {
                continue;
            }
            if (c == ' ') {
                sb.append("%s");
            } else if (c == '\'') {
                sb.append("'\\''");
            } else {
                sb.append(c);
            }
            n++;
        }
        if (n == 0) {
            return null;
        }
        return sb.append('\'').toString();
    }

    // ------------------------------------------------------- diagnóstico

    /** Só leitura: nada aqui aperta tecla, instala ou muda configuração da TV. */
    private static final String ROTEIRO_DIAGNOSTICO =
        "echo '== TV =='; "
        + "getprop ro.product.manufacturer; getprop ro.product.model; "
        + "echo \"Android $(getprop ro.build.version.release) (API $(getprop ro.build.version.sdk))\"; "
        + "echo '== usuario =='; id; "
        + "echo '== comando input (opcoes de keyevent) =='; "
        + "input 2>&1 | grep -i keyevent; "
        + "echo '== dispositivos de entrada =='; "
        + "for f in /dev/input/event*; do "
        + "if [ -w \"$f\" ]; then echo \"$f gravavel\"; "
        + "elif [ -r \"$f\" ]; then echo \"$f somente-leitura\"; "
        + "else echo \"$f sem-acesso\"; fi; done; "
        + "echo '== teclas por dispositivo =='; "
        + "getevent -lp 2>&1 | grep -E 'add device|name:|KEY_ENTER|KEY_OK|KEY_SELECT|"
        + "denied|could not|not found' | head -60";

    private void diagnosticar(String ip) throws Exception {
        String texto;
        try {
            garantirConexao(ip);
            texto = dadb.shell(ROTEIRO_DIAGNOSTICO).getAllOutput();
        } catch (TvInacessivelException e) {
            throw e;
        } catch (Exception e) {
            fecharConexao();
            garantirConexao(ip);
            texto = dadb.shell(ROTEIRO_DIAGNOSTICO).getAllOutput();
        }
        js("window.onDiag&&window.onDiag(" + JSONObject.quote(texto) + ")");
    }

    // ------------------------------------------------------- apps da TV

    private void listarApps(String ip) throws Exception {
        List<String> pacotes;
        try {
            garantirConexao(ip);
            pacotes = consultarApps();
        } catch (TvInacessivelException e) {
            throw e;
        } catch (Exception e) {
            fecharConexao();
            garantirConexao(ip);
            pacotes = consultarApps();
        }
        JSONArray arr = new JSONArray();
        for (String p : pacotes) {
            arr.put(p);
        }
        js("window.onApps&&window.onApps(" + arr.toString() + ")");
    }

    /** Apps que aparecem no menu da TV (LEANBACK) ou na lista comum (LAUNCHER). */
    private List<String> consultarApps() throws Exception {
        Set<String> set = new TreeSet<>();
        String q = "pm query-activities --brief -a android.intent.action.MAIN -c android.intent.category.";
        coletar(saida(q + "LEANBACK_LAUNCHER"), set);
        coletar(saida(q + "LAUNCHER"), set);
        if (set.isEmpty()) {
            coletar(saida("pm list packages -3"), set);   // plano B: apps instalados pelo usuário
        }
        return new ArrayList<>(set);
    }

    private static void coletar(String texto, Set<String> destino) {
        for (String linha : texto.split("\\r?\\n")) {
            Matcher m = LINHA_COMPONENTE.matcher(linha);
            if (m.matches()) {
                destino.add(m.group(1));
                continue;
            }
            m = LINHA_PACOTE.matcher(linha);
            if (m.matches()) {
                destino.add(m.group(1));
            }
        }
    }

    // ------------------------------------------------------- conexão

    private void garantirConexao(String ip) throws Exception {
        if (dadb != null && ip.equals(ipAtual)) {
            return;
        }
        fecharConexao();
        IOException semConexao = testarPorta(ip, TIMEOUT_REDE_MS);
        if (semConexao != null) {
            throw new TvInacessivelException(motivoSemConexao(semConexao));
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

    /** Null se a porta ADB abriu; senão, o erro de rede (para explicar o motivo). */
    private static IOException testarPorta(String ip, int timeoutMs) {
        try (Socket s = new Socket()) {
            s.connect(new InetSocketAddress(ip, PORTA), timeoutMs);
            return null;
        } catch (IOException e) {
            return e;
        } catch (IllegalArgumentException e) {
            return new IOException("ip invalido");
        }
    }

    private static boolean alcancavel(String ip, int timeoutMs) {
        return testarPorta(ip, timeoutMs) == null;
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

    // --------------------------------------------------- busca de TVs

    /** Procura, na rede Wi-Fi do celular (até uma /24), aparelhos com a porta do ADB aberta. */
    private void buscarTvs() {
        if (!buscando.compareAndSet(false, true)) {
            return;
        }
        Thread t = new Thread(() -> {
            int achadas = 0;
            ExecutorService pool = null;
            try {
                List<String> alvos = alvosDaRede();
                if (alvos.isEmpty()) {
                    fimBusca(0, "Conecte o celular ao Wi-Fi para procurar TVs.");
                    return;
                }
                pool = Executors.newFixedThreadPool(48);
                ExecutorCompletionService<String> cs = new ExecutorCompletionService<>(pool);
                for (final String ip : alvos) {
                    cs.submit(() -> alcancavel(ip, TIMEOUT_BUSCA_MS) ? ip : "");
                }
                for (int i = 0; i < alvos.size(); i++) {
                    String ip = cs.take().get();
                    if (!ip.isEmpty()) {
                        achadas++;
                        js("window.onScan&&window.onScan(" + JSONObject.quote(ip) + ")");
                    }
                }
                fimBusca(achadas, "");
            } catch (Exception e) {
                fimBusca(achadas, "Erro ao procurar: "
                    + (e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName()));
            } finally {
                if (pool != null) {
                    pool.shutdownNow();
                }
                buscando.set(false);
            }
        }, "tv-busca");
        t.setDaemon(true);
        t.start();
    }

    private void fimBusca(int n, String msg) {
        js("window.onScanEnd&&window.onScanEnd(" + n + "," + JSONObject.quote(msg) + ")");
    }

    /** Endereços da mesma rede do celular (prefere a interface wlan), no máximo 254 por vez. */
    private static List<String> alvosDaRede() throws Exception {
        Enumeration<NetworkInterface> en = NetworkInterface.getNetworkInterfaces();
        if (en == null) {
            return new ArrayList<>();
        }
        List<NetworkInterface> interfaces = Collections.list(en);
        for (int passo = 0; passo < 2; passo++) {
            for (NetworkInterface ni : interfaces) {
                boolean wlan = ni.getName() != null && ni.getName().startsWith("wlan");
                if (!ni.isUp() || ni.isLoopback() || (passo == 0 && !wlan)) {
                    continue;
                }
                for (InterfaceAddress ia : ni.getInterfaceAddresses()) {
                    InetAddress a = ia.getAddress();
                    if (!(a instanceof Inet4Address) || !a.isSiteLocalAddress()) {
                        continue;
                    }
                    byte[] b = a.getAddress();
                    int meu = ((b[0] & 255) << 24) | ((b[1] & 255) << 16) | ((b[2] & 255) << 8) | (b[3] & 255);
                    List<String> out = enderecosDaRede(meu, ia.getNetworkPrefixLength());
                    if (!out.isEmpty()) {
                        return out;
                    }
                }
            }
        }
        return new ArrayList<>();
    }

    /** Todos os endereços de host da rede do celular, limitada a uma /24 (e sem o próprio celular). */
    static List<String> enderecosDaRede(int meu, int prefixoReal) {
        int prefixo = Math.max(24, prefixoReal);
        int mascara = prefixo >= 32 ? -1 : (-1 << (32 - prefixo));
        int rede = meu & mascara;
        int total = prefixo >= 32 ? 1 : (1 << (32 - prefixo));
        List<String> out = new ArrayList<>();
        for (int i = 1; i < total - 1; i++) {
            int ip = rede + i;
            if (ip == meu) {
                continue;
            }
            out.add(((ip >>> 24) & 255) + "." + ((ip >>> 16) & 255) + "."
                + ((ip >>> 8) & 255) + "." + (ip & 255));
        }
        return out;
    }

    // ------------------------------------------------------------ ponte JS

    private void js(String codigo) {
        runOnUiThread(() -> {
            if (webView != null) {
                webView.evaluateJavascript(codigo, null);
            }
        });
    }

    /** Teclas de volume do celular viram volume da TV enquanto o controle está aberto. */
    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        int k = event.getKeyCode();
        if (volumeTv && !volumeIp.isEmpty()
                && (k == KeyEvent.KEYCODE_VOLUME_UP || k == KeyEvent.KEYCODE_VOLUME_DOWN)) {
            if (event.getAction() == KeyEvent.ACTION_DOWN) {
                fila.offer(new Tarefa(ENVIAR, volumeIp,
                    TECLA + (k == KeyEvent.KEYCODE_VOLUME_UP ? "24" : "25")));
            }
            return true;   // não mexe no volume do celular
        }
        return super.dispatchKeyEvent(event);
    }

    /** Botão "voltar" do Android: o app decide (fecha janela, volta ao início) ou sai. */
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
