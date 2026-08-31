package com.xm.bhgz;

import java.io.IOException;
import java.io.OutputStream;

/** 响应写入器: 支持一次性 JSON 或实时 SSE 流式(每块 flush)。 */
public class StreamSink {
    private final OutputStream os;
    private boolean started = false;

    public StreamSink(OutputStream os) { this.os = os; }

    private void write(String s) throws IOException {
        os.write(s.getBytes("UTF-8"));
        os.flush();
    }

    private void beginSse() throws IOException {
        if (started) return;
        started = true;
        write("HTTP/1.1 200 OK\r\nContent-Type: text/event-stream; charset=utf-8\r\n"
            + "Access-Control-Allow-Origin: *\r\nAccess-Control-Allow-Headers: *\r\n"
            + "Access-Control-Allow-Methods: POST,GET,OPTIONS\r\nConnection: close\r\n\r\n");
    }

    public void chunk(String json) throws IOException {
        beginSse();
        write("data: " + json + "\n\n");
        os.flush();
    }

    public void done() throws IOException {
        beginSse();
        write("data: [DONE]\n\n");
        os.flush();
    }

    public void json(String body) throws IOException {
        if (started) throw new IOException("already streaming");
        byte[] d = body.getBytes("UTF-8");
        write("HTTP/1.1 200 OK\r\nContent-Type: application/json; charset=utf-8\r\n"
            + "Access-Control-Allow-Origin: *\r\nAccess-Control-Allow-Headers: *\r\n"
            + "Access-Control-Allow-Methods: POST,GET,OPTIONS\r\nContent-Length: "
            + d.length + "\r\nConnection: close\r\n\r\n");
        os.write(d);
        os.flush();
    }
}
