package dev.andropkg.test.web;

import android.util.Base64;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.util.HashMap;
import java.util.Map;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;

/** A small website at 127.0.0.1, so that the test needs no network. */
final class Site {
    final String base, secure;
    final int closed;  // a port where nobody listens

    /** `key`: of the secure one, for localhost, signed by itself (keytool -genkeypair, "test key"). */
    Site(InputStream key) throws IOException, GeneralSecurityException {
        InetAddress here = InetAddress.getByName("127.0.0.1");
        ServerSocket none = new ServerSocket(0, 1, here);
        closed = none.getLocalPort();
        none.close();
        ServerSocket plain = new ServerSocket(0, 20, here);
        base = "http://127.0.0.1:" + plain.getLocalPort();
        listen(plain);
        KeyStore keys = KeyStore.getInstance("PKCS12");
        keys.load(key, "test key".toCharArray());
        KeyManagerFactory managers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        managers.init(keys, "test key".toCharArray());
        SSLContext tls = SSLContext.getInstance("TLS");
        tls.init(managers.getKeyManagers(), null, null);
        ServerSocket encrypted = tls.getServerSocketFactory().createServerSocket(0, 20, here);
        secure = "https://localhost:" + encrypted.getLocalPort();
        listen(encrypted);
    }

    private void listen(ServerSocket socket) {
        Thread t = new Thread(() -> {
            while (true) {
                try {
                    Socket s = socket.accept();
                    new Thread(() -> serve(s)).start();
                } catch (IOException e) {
                    return;
                }
            }
        });
        t.setDaemon(true);
        t.start();
    }

    private static String line(InputStream in) throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        for (int c; (c = in.read()) >= 0 && c != '\n'; ) if (c != '\r') b.write(c);
        return b.toString("UTF-8");
    }

    private void serve(Socket s) {
        try (Socket socket = s) {
            InputStream in = socket.getInputStream();
            String[] first = line(in).split(" ");
            if (first.length < 2) return;
            Map<String, String> h = new HashMap<>();
            for (String l; !(l = line(in)).isEmpty(); ) {
                int colon = l.indexOf(':');
                if (colon > 0) h.put(l.substring(0, colon).toLowerCase(), l.substring(colon + 1).trim());
            }
            String body = "";
            if (h.containsKey("content-length")) {
                byte[] b = new byte[Integer.parseInt(h.get("content-length"))];
                for (int n = 0, r; n < b.length && (r = in.read(b, n, b.length - n)) > 0; ) n += r;
                body = new String(b, "UTF-8");
            }
            String status = "200 OK", headers = "", type = "text/html; charset=utf-8", path = first[1], answer;
            if (path.equals("/headers")) {
                answer = page("headers", first[0] + " x-app=" + h.get("x-app") + " agent=" + h.get("user-agent") + " cookie=" + h.get("cookie"));
                headers = "Set-Cookie: site=1; Path=/\r\n";
            } else if (path.equals("/old")) {
                status = "302 Found";
                headers = "Location: /new\r\nSet-Cookie: moved=1; Path=/\r\n";
                answer = "";
            } else if (path.equals("/new")) {
                answer = page("new", "cookie=" + h.get("cookie"));
            } else if (path.equals("/post")) {
                answer = page("post", first[0] + " " + h.get("content-type") + " " + body);
            } else if (path.equals("/secret")) {
                String wanted = "Basic " + Base64.encodeToString("user:pass word".getBytes("UTF-8"), Base64.NO_WRAP);
                if (wanted.equals(h.get("authorization"))) {
                    answer = page("secret", "welcome");
                } else {
                    status = "401 Unauthorized";
                    headers = "WWW-Authenticate: Basic realm=\"the realm\"\r\n";
                    answer = page("refused", "no");
                }
            } else if (path.equals("/file")) {
                type = "application/octet-stream";
                headers = "Content-Disposition: attachment; filename=\"data.bin\"\r\n";
                answer = "0123456789";
            } else if (path.equals("/links")) {
                answer = page("links", "<a id=own href='/new'>new</a><a id=mail href='mailto:a@example.com'>mail</a>"
                        + "<a id=odd href='nobody://x'>odd</a><a id=blank target=_blank href='/new'>blank</a>");
            } else if (path.equals("/long")) {
                answer = page("long", "<div style='height:3000px'>top needle</div><p>Needle end</p>");
            } else if (path.equals("/short")) {
                answer = "<!DOCTYPE html><html><head><title>short</title></head><body style='margin:0'><div style='height:123px'></div></body></html>";
            } else {
                status = "404 Not Found";
                answer = page("missing", "no such page");
            }
            byte[] b = answer.getBytes("UTF-8");
            socket.getOutputStream().write(("HTTP/1.1 " + status + "\r\nContent-Type: " + type + "\r\n" + headers + "Content-Length: "
                    + b.length + "\r\nConnection: close\r\n\r\n").getBytes("UTF-8"));
            socket.getOutputStream().write(b);
            socket.getOutputStream().flush();
        } catch (IOException e) {
            // the browser went away
        }
    }

    private static String page(String title, String body) {
        return "<!DOCTYPE html><html><head><title>" + title + "</title><link rel=icon href='data:,'></head><body>" + body + "</body></html>";
    }
}
