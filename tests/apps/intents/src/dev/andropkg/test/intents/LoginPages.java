package dev.andropkg.test.intents;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;

/**
 * A website to sign in at. With ANDROPKG_TEST_SIGNIN (on a device, with the real browser) it is
 * served by the app itself: a page, a form that sends itself after a while, and the redirect.
 */
final class LoginPages {
    static String start() {
        if (System.getenv("ANDROPKG_TEST_SIGNIN") == null) return "https://login.example.org";
        try {
            ServerSocket s = new ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"));
            Thread t = new Thread(() -> serve(s));
            t.setDaemon(true);
            t.start();
            return "http://127.0.0.1:" + s.getLocalPort();
        } catch (java.io.IOException e) {
            throw new RuntimeException(e);
        }
    }

    private static void serve(ServerSocket server) {
        while (true) {
            try (Socket s = server.accept()) {
                BufferedReader in = new BufferedReader(new InputStreamReader(s.getInputStream(), StandardCharsets.UTF_8));
                String request = in.readLine(), cookie = "none";
                for (String h; (h = in.readLine()) != null && !h.isEmpty(); ) if (h.toLowerCase().startsWith("cookie:")) cookie = h.substring(7).trim();
                if (request == null) continue;
                MainActivity.log("site: " + request + " cookie=" + cookie);
                String page = null, more = "";
                if (request.contains(" /authorize?")) {
                    more = "Set-Cookie: visit=1; Path=/; Max-Age=3600\r\n";
                    page = "<html><head><meta name=viewport content='width=device-width'><title>Sign in</title></head>"
                            + "<body style='font: 18px -apple-system; padding: 2em'><h2>Sign in</h2><form action='/next' method=get>"
                            + "<p><input name=user value=me><p><input type=password name=password value=secret><p><button>Sign in</button></form>"
                            + "<script>setTimeout(() => document.forms[0].submit(), 4000)</script></body></html>";
                } else if (request.contains(" /next?")) {
                    more = "Location: https://app.example.com/signin/done?code=88\r\n";
                }
                byte[] body = page == null ? new byte[0] : page.getBytes(StandardCharsets.UTF_8);
                OutputStream out = s.getOutputStream();
                out.write(("HTTP/1.1 " + (page != null ? "200 OK" : more.isEmpty() ? "404 Not Found" : "302 Found") + "\r\n" + more
                        + "Content-Type: text/html\r\nContent-Length: " + body.length + "\r\nConnection: close\r\n\r\n")
                        .getBytes(StandardCharsets.UTF_8));
                out.write(body);
                out.flush();
            } catch (java.io.IOException e) {
                MainActivity.log("site: " + e);
            }
        }
    }
}
