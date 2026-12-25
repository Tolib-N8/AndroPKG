package dev.andropkg.test.player;

import java.io.BufferedReader;
import java.io.Closeable;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;

/** Serves one file, from whatever place in it. It can be told to stop for a while after so many bytes. */
class Server implements Closeable {
    private final ServerSocket socket = new ServerSocket(0, 10, InetAddress.getByName("127.0.0.1"));
    private final File file;
    private final String name;
    private final int stopAt, stopMs;
    volatile String header;
    volatile boolean ranged;

    /** Without a file it knows nothing. */
    Server(File file, String name, int stopAt, int stopMs) throws IOException {
        this.file = file;
        this.name = name;
        this.stopAt = stopAt;
        this.stopMs = stopMs;
        new Thread(() -> {
            while (true) {
                try {
                    Socket s = socket.accept();
                    new Thread(() -> serve(s), "server").start();
                } catch (IOException e) {
                    return;  // closed
                }
            }
        }, "server").start();
    }

    String url() { return "http://127.0.0.1:" + socket.getLocalPort() + "/" + name; }

    private void serve(Socket s) {
        try (Socket client = s) {
            BufferedReader in = new BufferedReader(new InputStreamReader(client.getInputStream()));
            long from = 0;
            for (String line; (line = in.readLine()) != null && !line.isEmpty(); ) {
                if (line.startsWith("X-Test: ")) header = line.substring(8);
                if (line.startsWith("Range: bytes=")) {
                    from = Long.parseLong(line.substring(13, line.indexOf('-')));
                    ranged = true;
                }
            }
            OutputStream out = client.getOutputStream();
            if (file == null) {
                out.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".getBytes());
                return;
            }
            long size = file.length();
            out.write((from == 0 ? "HTTP/1.1 200 OK\r\n" : "HTTP/1.1 206 Partial Content\r\nContent-Range: bytes " + from + "-" + (size - 1) + "/" + size + "\r\n")
                    .concat("Content-Length: " + (size - from) + "\r\nConnection: close\r\n\r\n").getBytes());
            try (RandomAccessFile f = new RandomAccessFile(file, "r")) {
                f.seek(from);
                byte[] b = new byte[1024];
                long at = from;
                for (int n; (n = f.read(b)) > 0; at += n) {
                    if (stopMs > 0 && at < stopAt && at + n >= stopAt) Thread.sleep(stopMs);
                    out.write(b, 0, n);
                }
            }
        } catch (IOException | InterruptedException e) {
            // (The client had enough.)
        }
    }

    @Override public void close() throws IOException { socket.close(); }
}
