package dev.andropkg.test.answers;

import android.system.Os;
import android.system.OsConstants;
import java.io.FileDescriptor;
import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.MulticastSocket;
import java.net.PortUnreachableException;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.net.StandardProtocolFamily;
import java.net.StandardSocketOptions;
import java.nio.ByteBuffer;
import java.nio.channels.DatagramChannel;
import java.nio.channels.SelectionKey;
import java.nio.channels.Selector;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;

/** UDP and the options of sockets, as java.net, NIO and Os have them. (Java's sockets are IPv6 ones that carry IPv4, too.) */
final class Datagrams {
    private interface Part { Object run() throws Exception; }

    private static String part(Part p) {
        try {
            return String.valueOf(p.run());
        } catch (Exception e) {
            return e.toString();
        }
    }

    private static DatagramPacket packet(String text, InetAddress to, int port) {
        return new DatagramPacket(text.getBytes(), text.length(), to, port);
    }

    private static String take(DatagramSocket s) throws IOException {
        s.setSoTimeout(2000);
        DatagramPacket p = new DatagramPacket(new byte[100], 100);
        s.receive(p);
        return new String(p.getData(), 0, p.getLength());
    }

    static String udp() throws Exception {
        InetAddress four = InetAddress.getByName("127.0.0.1"), six = InetAddress.getByName("::1");
        return part(() -> {
            try (DatagramSocket a = new DatagramSocket(0); DatagramSocket b = new DatagramSocket()) {
                b.send(packet("there", four, a.getLocalPort()));
                a.setSoTimeout(2000);
                DatagramPacket p = new DatagramPacket(new byte[10], 10);
                a.receive(p);
                a.send(packet("back", p.getAddress(), p.getPort()));
                b.send(packet("six", six, a.getLocalPort()));
                return p.getAddress() + " " + take(b) + " " + take(a);
            }
        }) + ", " + part(() -> {
            try (DatagramSocket a = new DatagramSocket(0, four); DatagramSocket b = new DatagramSocket()) {
                b.connect(four, a.getLocalPort());
                b.send(new DatagramPacket("connected".getBytes(), 9));
                String first = take(a);
                b.disconnect();  // (Darwin's connect() to nobody does it, but says that it failed)
                b.send(packet("free", four, a.getLocalPort()));
                return first + " " + take(a) + " " + b.isConnected();
            }
        }) + ", " + part(() -> {
            try (DatagramSocket a = new DatagramSocket()) {
                a.connect(four, 9);
                a.setSoTimeout(500);
                a.send(new DatagramPacket(new byte[1], 1));
                a.receive(new DatagramPacket(new byte[1], 1));
                return "?";
            } catch (PortUnreachableException e) {
                return "unreachable";
            }
        }) + ", " + part(() -> {
            try (DatagramSocket a = new DatagramSocket()) {
                a.setSoTimeout(30);
                a.receive(new DatagramPacket(new byte[1], 1));
                return "?";
            } catch (SocketTimeoutException e) {
                return "timed out";
            }
        }) + ", " + part(() -> {
            // An IPv4 socket gets IPv4 addresses; port 0 is asked for by those who want to know whether there is a route.
            FileDescriptor s = Os.socket(OsConstants.AF_INET, OsConstants.SOCK_DGRAM, 0), to = Os.socket(OsConstants.AF_INET, OsConstants.SOCK_DGRAM, 0);
            Os.bind(to, four, 0);
            int sent = Os.sendto(s, new byte[] {1, 2, 3}, 0, 3, 0, four, ((InetSocketAddress) Os.getsockname(to)).getPort());
            Os.connect(s, four, 0);
            Os.close(s);
            Os.close(to);
            return sent + " routed";
        });
    }

    static String options() throws Exception {
        InetAddress four = InetAddress.getByName("127.0.0.1");
        return part(() -> {
            try (DatagramSocket a = new DatagramSocket()) {
                a.setReuseAddress(true);
                a.setBroadcast(false);
                a.setTrafficClass(0x10);
                a.setReceiveBufferSize(100000);
                return a.getReuseAddress() + " " + a.getBroadcast() + " " + a.getTrafficClass() + " " + (a.getReceiveBufferSize() >= 100000);
            }
        }) + ", " + part(() -> {
            try (ServerSocket l = new ServerSocket(0, 5, four); Socket s = new Socket(four, l.getLocalPort())) {
                s.setTrafficClass(8);
                s.setKeepAlive(true);
                s.setSoLinger(true, 3);
                s.setSendBufferSize(64 << 20);  // (gets what there is)
                return s.getTrafficClass() + " " + s.getKeepAlive() + " " + s.getSoLinger() + " " + (s.getSendBufferSize() >= 100000);
            }
        }) + ", " + part(() -> {
            try (ServerSocketChannel l = ServerSocketChannel.open(); SocketChannel c = SocketChannel.open()) {
                l.setOption(StandardSocketOptions.SO_REUSEADDR, true).setOption(StandardSocketOptions.SO_RCVBUF, 100000).bind(new InetSocketAddress(four, 0));
                c.setOption(StandardSocketOptions.SO_KEEPALIVE, true).setOption(StandardSocketOptions.TCP_NODELAY, true)
                        .setOption(StandardSocketOptions.SO_SNDBUF, 200000).setOption(StandardSocketOptions.SO_LINGER, 5)
                        .setOption(StandardSocketOptions.IP_TOS, 0x10).connect(l.getLocalAddress());
                return l.getOption(StandardSocketOptions.SO_REUSEADDR) + " " + c.getOption(StandardSocketOptions.SO_KEEPALIVE) + " "
                        + c.getOption(StandardSocketOptions.TCP_NODELAY) + " " + c.getOption(StandardSocketOptions.SO_LINGER) + " "
                        + c.getOption(StandardSocketOptions.IP_TOS) + " " + c.socket().getKeepAlive();
            }
        }) + ", " + part(() -> {
            // (Several listen to one port, as those who look for devices do.)
            try (MulticastSocket a = new MulticastSocket(0); MulticastSocket b = new MulticastSocket(a.getLocalPort())) {
                a.setTimeToLive(3);
                a.setLoopbackMode(false);
                for (String g : new String[] {"239.1.2.3", "ff02::1:2345"}) {
                    a.joinGroup(InetAddress.getByName(g));
                    a.leaveGroup(InetAddress.getByName(g));
                }
                return a.getTimeToLive() + " " + a.getLoopbackMode() + " " + (a.getLocalPort() == b.getLocalPort());
            }
        });
    }

    static String channels() throws Exception {
        InetAddress four = InetAddress.getByName("127.0.0.1");
        return part(() -> {
            try (DatagramChannel a = DatagramChannel.open().bind(new InetSocketAddress(four, 0)); DatagramChannel b = DatagramChannel.open()) {
                b.connect(a.getLocalAddress());
                b.write(ByteBuffer.wrap("one ".getBytes()));
                b.disconnect();
                b.send(ByteBuffer.wrap("two".getBytes()), a.getLocalAddress());
                a.configureBlocking(false);
                Selector s = Selector.open();
                a.register(s, SelectionKey.OP_READ);
                ByteBuffer t = ByteBuffer.allocate(20);
                for (int i = 0; i < 20 && t.position() < 7; i++, s.select(100)) a.receive(t);
                s.close();
                return new String(t.array(), 0, t.position());
            }
        }) + ", " + part(() -> {
            try (DatagramChannel a = DatagramChannel.open(StandardProtocolFamily.INET)) {
                a.setOption(StandardSocketOptions.SO_REUSEADDR, true).setOption(StandardSocketOptions.IP_MULTICAST_TTL, 2)
                        .setOption(StandardSocketOptions.IP_MULTICAST_LOOP, false).setOption(StandardSocketOptions.IP_TOS, 8)
                        .setOption(StandardSocketOptions.SO_BROADCAST, true).setOption(StandardSocketOptions.SO_RCVBUF, 100000);
                return a.getOption(StandardSocketOptions.IP_MULTICAST_TTL) + " " + a.getOption(StandardSocketOptions.IP_MULTICAST_LOOP) + " "
                        + a.getOption(StandardSocketOptions.IP_TOS) + " " + a.getOption(StandardSocketOptions.SO_BROADCAST);
            }
        });
    }
}
