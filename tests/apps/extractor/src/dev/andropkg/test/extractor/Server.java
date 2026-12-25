package dev.andropkg.test.extractor;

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

/** Serves one file, from whatever place in it (or not, if it has no `ranges`): the first megabyte at once, then slowly. */
class Server implements Closeable {
    private final ServerSocket socket = new ServerSocket(0, 10, InetAddress.getByName("127.0.0.1"));
    private final File file;
    private final boolean ranges;
    volatile String header;
    volatile long sent;
    volatile int requests;

    Server(File file, boolean ranges) throws IOException {
        this.file = file;
        this.ranges = ranges;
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

    String url() { return "http://127.0.0.1:" + socket.getLocalPort() + "/film.mp4"; }

    private void serve(Socket s) {
        try (Socket client = s) {
            BufferedReader in = new BufferedReader(new InputStreamReader(client.getInputStream()));
            long from = 0;
            for (String line; (line = in.readLine()) != null && !line.isEmpty(); ) {
                if (line.startsWith("X-Test: ")) header = line.substring(8);
                if (ranges && line.startsWith("Range: bytes=")) from = Long.parseLong(line.substring(13, line.indexOf('-')));
            }
            OutputStream out = client.getOutputStream();
            if (file == null) {
                out.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".getBytes());
                return;
            }
            requests++;
            long size = file.length();
            out.write((from == 0 ? "HTTP/1.1 200 OK\r\n" : "HTTP/1.1 206 Partial Content\r\nContent-Range: bytes " + from + "-" + (size - 1) + "/" + size + "\r\n")
                    .concat("Content-Length: " + (size - from) + "\r\nConnection: close\r\n\r\n").getBytes());
            try (RandomAccessFile f = new RandomAccessFile(file, "r")) {
                f.seek(from);
                byte[] b = new byte[65536];
                int had = 0;
                for (int n; (n = f.read(b)) > 0; sent += n, had += n) {
                    out.write(b, 0, n);
                    if (had > 1 << 20) Thread.sleep(5);
                }
            }
        } catch (IOException | InterruptedException e) {
            // (The client had enough.)
        }
    }

    @Override public void close() throws IOException { socket.close(); }
}
