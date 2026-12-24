package dev.andropkg.test.downloads;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.HashMap;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicInteger;

/** A web server with files, one of which breaks off halfway the first time. */
final class Server extends Thread {
    static final byte[] DATA = new byte[900_001];
    static {
        for (int i = 0; i < DATA.length; i++) DATA[i] = (byte) (i * 31 + (i >> 8));
    }

    final ServerSocket socket;
    final Map<String, byte[]> files = new HashMap<>();
    final AtomicInteger cuts = new AtomicInteger();

    /** `port`: the last run's, or 0. */
    Server(int port) throws IOException {
        setDaemon(true);
        socket = new ServerSocket();
        socket.setReuseAddress(true);
        socket.bind(new InetSocketAddress(port));
    }

    String url(String path) { return "http://127.0.0.1:" + socket.getLocalPort() + path; }

    @Override
    public void run() {
        try {
            while (true) {
                Socket s = socket.accept();
                Thread t = new Thread(() -> serve(s));
                t.setDaemon(true);
                t.start();
            }
        } catch (IOException e) {
            Say.log("server: " + e);
        }
    }

    private void serve(Socket s) {
        try (Socket c = s) {
            BufferedReader in = new BufferedReader(new InputStreamReader(c.getInputStream(), "ISO-8859-1"));
            String path = in.readLine().split(" ")[1];
            Map<String, String> h = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
            for (String l; (l = in.readLine()) != null && !l.isEmpty(); ) h.put(l.substring(0, l.indexOf(':')), l.substring(l.indexOf(':') + 1).trim());
            OutputStream out = c.getOutputStream();
            String range = h.get("Range");
            Say.log("GET " + path + (range != null ? " " + range + " if " + h.get("If-Range") : "")
                    + (h.containsKey("X-Test") ? " X-Test=" + h.get("X-Test") : ""));
            if (path.equals("/plain")) Say.log("agent " + h.get("User-Agent"));
            if (path.equals("/moved")) {
                head(out, "302 Found", "Location: /plain?after=redirect");
                return;
            }
            if (path.equals("/loop")) {
                head(out, "302 Found", "Location: /loop");
                return;
            }
            byte[] data = path.startsWith("/plain") ? "plain text".getBytes() : path.equals("/slow") || path.equals("/slower") || path.equals("/cut") ? DATA
                    : files.get(path);
            if (data == null) {
                head(out, "404 Not Found");
                return;
            }
            int from = range == null ? 0 : Integer.parseInt(range.replaceAll("bytes=(\\d+)-", "$1"));
            head(out, from > 0 ? "206 Partial Content" : "200 OK", "Content-Length: " + (data.length - from),
                    "Accept-Ranges: bytes", "ETag: \"v1\"",
                    from > 0 ? "Content-Range: bytes " + from + "-" + (data.length - 1) + "/" + data.length : "X-Whole: yes",
                    path.startsWith("/plain") ? "Content-Type: text/plain; charset=utf-8" : "Content-Type: application/octet-stream",
                    path.startsWith("/plain") ? "Content-Disposition: attachment; filename=\"fallback.txt\"; filename*=UTF-8''%D0%BF%D1%80%D0%B8%D0%B2%D0%B5%D1%82.txt"
                            : "X-Name: none");
            int to = path.equals("/cut") && cuts.getAndIncrement() == 0 ? data.length / 2 : data.length;
            for (int i = from; i < to; i += 30_000) {
                out.write(data, i, Math.min(30_000, to - i));
                out.flush();
                if (path.startsWith("/slow")) Thread.sleep(path.equals("/slow") ? 60 : 300);
            }
        } catch (Exception e) {
            // (the client went away)
        }
    }

    private static void head(OutputStream out, String status, String... headers) throws IOException {
        StringBuilder b = new StringBuilder("HTTP/1.1 " + status + "\r\nConnection: close\r\n");
        for (String h : headers) b.append(h).append("\r\n");
        out.write(b.append("\r\n").toString().getBytes("ISO-8859-1"));
        out.flush();
    }
}
