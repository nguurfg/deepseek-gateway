package com.xm.bhgz;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.HashMap;
import java.util.Map;

/** 极简 HTTP 服务(ServerSocket + 纯字节解析), handler 直接写 socket, 支持真流式。 */
public class LocalServer {
    public interface Handler {
        void handle(String method, String path, String body, OutputStream os) throws Exception;
    }
    public interface Listener {
        void onEvent(String s);
    }

    private final ServerSocket server;
    private final Handler handler;
    private final int port;
    private volatile boolean running;
    private Thread acceptThread;
    private Listener listener;
    public void setListener(Listener l) { this.listener = l; }
    private void fire(String s) { if (listener != null) { try { listener.onEvent(s); } catch (Exception e) {} } }

    public LocalServer(int port, Handler h) throws java.io.IOException {
        this.port = port;
        this.server = new ServerSocket(port);
        this.handler = h;
    }
    public int getPort() { return port; }

    public void start() {
        running = true;
        acceptThread = new Thread(new Runnable() {
            @Override public void run() {
                while (running) {
                    try {
                        Socket s = server.accept();
                        fire("ACCEPT " + s.getInetAddress().getHostAddress() + ":" + s.getPort());
                        new Thread(new ConnTask(s)).start();
                    } catch (Exception e) {
                        if (running) e.printStackTrace();
                    }
                }
            }
        });
        acceptThread.start();
    }
    public void stop() {
        running = false;
        try { server.close(); } catch (Exception e) {}
    }

    /** 发送一个 JSON HTTP 响应。 */
    public static void sendJson(OutputStream os, String json) throws java.io.IOException {
        byte[] d = json.getBytes("UTF-8");
        String head = "HTTP/1.1 200 OK\r\n"
            + "Content-Type: application/json; charset=utf-8\r\n"
            + "Access-Control-Allow-Origin: *\r\n"
            + "Access-Control-Allow-Headers: *\r\n"
            + "Access-Control-Allow-Methods: POST,GET,OPTIONS\r\n"
            + "Content-Length: " + d.length + "\r\n"
            + "Connection: close\r\n\r\n";
        os.write(head.getBytes("UTF-8"));
        os.write(d);
        os.flush();
    }

    /** 发送 SSE(流式) 响应头。 */
    public static void sendSseHead(OutputStream os) throws java.io.IOException {
        String head = "HTTP/1.1 200 OK\r\n"
            + "Content-Type: text/event-stream; charset=utf-8\r\n"
            + "Access-Control-Allow-Origin: *\r\n"
            + "Access-Control-Allow-Headers: *\r\n"
            + "Access-Control-Allow-Methods: POST,GET,OPTIONS\r\n"
            + "Cache-Control: no-cache\r\n"
            + "Connection: close\r\n\r\n";
        os.write(head.getBytes("UTF-8"));
        os.flush();
    }

    /** 发送 SSE 结束标记 [DONE]。 */
    public static void sendSseDone(OutputStream os) throws java.io.IOException {
        os.write("data: [DONE]\n\n".getBytes("UTF-8"));
        os.flush();
    }

    private class ConnTask implements Runnable {
        private final Socket s;
        ConnTask(Socket s) { this.s = s; }

        @Override public void run() {
            try {
                s.setSoTimeout(120000);
                InputStream is = s.getInputStream();
                ByteArrayOutputStream headBuf = new ByteArrayOutputStream();
                while (true) {
                    int b = is.read();
                    if (b < 0) break;
                    headBuf.write(b);
                    byte[] arr = headBuf.toByteArray();
                    int n = arr.length;
                    if (n >= 4 && arr[n-4]=='\r' && arr[n-3]=='\n' && arr[n-2]=='\r' && arr[n-1]=='\n') break;
                }
                String headStr = new String(headBuf.toByteArray(), "UTF-8");
                int idx = headStr.indexOf("\r\n\r\n");
                String reqHead = idx >= 0 ? headStr.substring(0, idx) : headStr;
                String[] hlines = reqHead.split("\r\n");
                if (hlines.length == 0 || hlines[0].length() == 0) { s.close(); return; }
                String reqLine = hlines[0];
                fire("REQ " + reqLine);
                String[] rp = reqLine.split(" ");
                String method = rp.length > 0 ? rp[0] : "";
                String path = rp.length > 1 ? rp[1] : "/";
                Map<String,String> h = new HashMap<String,String>();
                int contentLength = 0;
                for (int i = 1; i < hlines.length; i++) {
                    int c = hlines[i].indexOf(':');
                    if (c > 0) {
                        String k = hlines[i].substring(0, c).trim().toLowerCase();
                        String v = hlines[i].substring(c + 1).trim();
                        h.put(k, v);
                        if ("content-length".equals(k)) contentLength = Integer.parseInt(v);
                    }
                }
                fire("HDR " + h.toString());
                String body = "";
                if (contentLength > 0) {
                    byte[] buf = new byte[contentLength];
                    int off = 0;
                    while (off < contentLength) { int r = is.read(buf, off, contentLength - off); if (r < 0) break; off += r; }
                    body = new String(buf, 0, off, "UTF-8");
                } else if (h.get("transfer-encoding") != null
                        && h.get("transfer-encoding").toLowerCase().contains("chunked")) {
                    body = readChunked(is);
                }
                fire("BODY len=" + body.length());
                if ("OPTIONS".equalsIgnoreCase(method)) { sendJson(s.getOutputStream(), "{\"ok\":true}"); return; }
                OutputStream os = s.getOutputStream();
                try { handler.handle(method, path, body, os); }
                catch (Exception e) { sendJson(os, "{\"error\":{\"message\":\"server error: " + e.getMessage() + "\"}}"); }
                os.flush();
            } catch (Exception e) {
                try { sendJson(s.getOutputStream(), "{\"error\":{\"message\":\"server error: " + e.getMessage() + "\"}}"); }
                catch (Exception x) { }
            } finally {
                try { s.close(); } catch (Exception e) { }
            }
        }

        private String readChunked(InputStream is) throws java.io.IOException {
            ByteArrayOutputStream body = new ByteArrayOutputStream();
            while (true) {
                String sizeLine = readLine(is);
                if (sizeLine == null) break;
                String sz = sizeLine.trim();
                int sIdx = sz.indexOf(';');
                if (sIdx >= 0) sz = sz.substring(0, sIdx);
                int size;
                try { size = Integer.parseInt(sz, 16); } catch (Exception e) { break; }
                if (size <= 0) { readLine(is); break; }
                byte[] buf = new byte[size];
                int off = 0;
                while (off < size) { int r = is.read(buf, off, size - off); if (r < 0) break; off += r; }
                body.write(buf, 0, off);
                readLine(is);
            }
            return new String(body.toByteArray(), "UTF-8");
        }
        private String readLine(InputStream is) throws java.io.IOException {
            ByteArrayOutputStream buf = new ByteArrayOutputStream();
            int b;
            while ((b = is.read()) != -1) { if (b == '\n') break; if (b != '\r') buf.write(b); }
            return new String(buf.toByteArray(), "UTF-8");
        }
    }
}
