package com.xm.bhgz;


import android.app.Activity;
import android.content.SharedPreferences;
import android.os.Bundle;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.TextView;
import android.widget.Toast;
import java.net.Inet4Address;
import java.net.NetworkInterface;
import java.util.Enumeration;

public class MainActivity extends Activity {
    private EditText email, password, query;
    private TextView tvToken, tvUrl, status, thinkHeader, think, answer, tvLog;
    private Button btnLogin, btnServer, go;
    private volatile boolean running = false;
    private boolean showThink = false;
    private final DeepSeekClient client = new DeepSeekClient();
    private LocalServer localServer;
    private SharedPreferences prefs;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);
        prefs = getSharedPreferences("deepseek", MODE_PRIVATE);
        email = (EditText) findViewById(R.id.email);
        password = (EditText) findViewById(R.id.password);
        query = (EditText) findViewById(R.id.query);
        tvToken = (TextView) findViewById(R.id.tvToken);
        tvUrl = (TextView) findViewById(R.id.tvUrl);
        tvLog = (TextView) findViewById(R.id.tvLog);
        status = (TextView) findViewById(R.id.status);
        thinkHeader = (TextView) findViewById(R.id.thinkHeader);
        think = (TextView) findViewById(R.id.think);
        answer = (TextView) findViewById(R.id.answer);
        btnLogin = (Button) findViewById(R.id.btnLogin);
        btnServer = (Button) findViewById(R.id.btnServer);
        go = (Button) findViewById(R.id.go);

        String savedEmail = prefs.getString("email", "");
        String savedToken = prefs.getString("token", "");
        if (savedEmail.length() > 0) email.setText(savedEmail);
        if (savedToken.length() > 0) { client.setToken(savedToken); showToken(savedToken); }

        btnLogin.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                final String em = email.getText().toString().trim();
                final String pw = password.getText().toString().trim();
                if (em.length() == 0 || pw.length() == 0) { toast("请输入邮箱和密码"); return; }
                status.setText("登录中…");
                new Thread(new Runnable() { public void run() {
                    try {
                        String tok = client.login(em, pw);
                        prefs.edit().putString("email", em).putString("token", tok).apply();
                        showToken(tok);
                        postStatus("登录成功，token 已保存");
                    } catch (Exception e) { postStatus("登录失败: " + e.getMessage()); }
                }}).start();
            }
        });

        btnServer.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                if (localServer != null) { localServer.stop(); localServer = null; btnServer.setText("启动本地服务"); tvUrl.setText("服务未启动"); toast("服务已停止"); }
                else { startServer(); }
            }
        });

        thinkHeader.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                showThink = !showThink;
                think.setVisibility(showThink ? View.VISIBLE : View.GONE);
                thinkHeader.setText(showThink ? "思考过程 ▾" : "思考过程 ▸");
            }
        });

        go.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                if (running) return;
                if (client.getToken() == null || client.getToken().length() == 0) { toast("请先登录"); return; }
                final String q = query.getText().toString().trim();
                if (q.length() == 0) { toast("请输入问题"); return; }
                running = true;
                answer.setText(""); think.setText(""); think.setVisibility(View.GONE);
                thinkHeader.setVisibility(View.GONE);
                status.setText("正在发起…");
                new Thread(new Runnable() { public void run() { runFlow(q); } }).start();
            }
        });
    }

    private void startServer() {
        try {
            final int port = 8080;
            localServer = new LocalServer(port, new LocalServer.Handler() {
                @Override public void handle(String method, String path, String body, java.io.OutputStream os) throws Exception {
                    log("<- " + method + " " + path);
                    String p = path == null ? "" : path.toLowerCase();
                    if (p.contains("models")) { LocalServer.sendJson(os, client.openAiModels()); }
                    else if (p.contains("chat/completions") || p.contains("completion")) {
                        boolean stream = true;
                        try {
                            org.json.JSONObject req = new org.json.JSONObject(body);
                            stream = req.optBoolean("stream", true);
                        } catch (Exception e) { stream = true; }
                        if (stream) {
                            log("-> stream");
                            client.streamOpenAi(os, body);
                            log("=== ctx ===\n" + DeepSeekClient.dbgSnapshot().trim());
                        } else {
                            log("-> json");
                            LocalServer.sendJson(os, client.openAiChat(body));
                            log("=== ctx ===\n" + DeepSeekClient.dbgSnapshot().trim());
                        }
                    }
                    else if (p.contains("health")) { LocalServer.sendJson(os, "{\"ok\":true}"); }
                    else { LocalServer.sendJson(os, "{\"error\":{\"message\":\"未知路径: " + path + "\"}}"); }
                }
            });
            localServer.setListener(new LocalServer.Listener() {
                @Override public void onEvent(String ev) { log("[net] " + ev); }
            });
            localServer.start();
            String ip = localIp();
            tvUrl.setText("http://" + ip + ":" + port + "/v1/chat/completions");
            btnServer.setText("停止本地服务");
            toast("本地服务已启动");
        } catch (Exception e) {
            toast("启动失败: " + e.getMessage());
        }
    }

    private void runFlow(final String q) {
        try {
            postStatus("建会话…"); final String sid = client.createSession();
            postStatus("取PoW挑战…"); final DeepSeekClient.PowChallenge pc = client.getPowChallenge();
            postStatus("计算PoW…"); final long ans = client.solvePow(pc);
            postStatus("发送搜索对话…");
            final String sse = client.chat(sid, q, "default", true, ans, pc);
            final String[] parts = DeepSeekClient.parseSse(sse);
            runOnUiThread(new Runnable() { public void run() {
                answer.setText(parts[1] != null && parts[1].length() > 0 ? parts[1] : sse);
                if (parts[0] != null && parts[0].length() > 0) {
                    think.setText(parts[0]); thinkHeader.setVisibility(View.VISIBLE);
                    think.setVisibility(View.GONE); showThink = false; thinkHeader.setText("思考过程 ▸");
                }
                status.setText("完成");
            }});
        } catch (final Exception e) {
            postStatus("失败: " + e.getClass().getSimpleName() + ": " + e.getMessage());
        } finally { running = false; }
    }

    private void showToken(final String tok) {
        runOnUiThread(new Runnable() { public void run() {
            tvToken.setText("token: " + (tok.length() > 30 ? tok.substring(0, 30) + "…" : tok));
        }});
    }
    private void postStatus(final String s) {
        runOnUiThread(new Runnable() { public void run() { status.setText(s); } });
    }
    private void toast(final String s) { runOnUiThread(new Runnable() { public void run() { Toast.makeText(MainActivity.this, s, Toast.LENGTH_SHORT).show(); } }); }

    private void log(final String s) {
        runOnUiThread(new Runnable() { public void run() {
            String cur = tvLog.getText().toString();
            String line = (cur.length() > 0 ? cur + "\n" : "") + s;
            if (line.length() > 4000) line = line.substring(line.length() - 4000);
            tvLog.setText(line);
            tvLog.scrollTo(0, 0);
        }});
    }

    private String localIp() {
        try {
            Enumeration<NetworkInterface> nis = NetworkInterface.getNetworkInterfaces();
            while (nis.hasMoreElements()) {
                NetworkInterface ni = nis.nextElement();
                if (!ni.isUp()) continue;
                Enumeration<java.net.InetAddress> addrs = ni.getInetAddresses();
                while (addrs.hasMoreElements()) {
                    java.net.InetAddress a = addrs.nextElement();
                    if (a instanceof Inet4Address && !a.isLoopbackAddress()) return a.getHostAddress();
                }
            }
        } catch (Exception e) { }
        return "127.0.0.1";
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        if (localServer != null) { localServer.stop(); localServer = null; }
    }
}
