package dev.andropkg.system.webview;

import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.util.Base64;
import android.util.Log;
import android.webkit.WebMessage;
import android.webkit.WebMessagePort;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * What an app and the pages of one web view say to each other: postWebMessage, the ports of
 * createWebMessageChannel, and androidx.webkit's WebMessageListener ({@link Compat}). In the page,
 * PageScripts.MESSAGES is the other side.
 */
final class Messages {
    private static final String TAG = "andropkg-webview";
    /** Ports of all web views: one can go from one to another. */
    private static final Object LOCK = new Object();
    private static final Handler UI = new Handler(Looper.getMainLooper());
    private static long lastPort;

    /** A string or bytes, and the ports that go with it. */
    static final class Message {
        final Object data;
        final End[] ends;

        Message(Object data, End[] ends) {
            this.data = data;
            this.ends = ends;
        }

        /** `ports` belong to who receives it from now on. */
        static Message of(Object data, WebMessagePort[] ports, Port by) {
            int n = ports == null ? 0 : ports.length;
            synchronized (LOCK) {
                for (int i = 0; i < n; i++) {
                    Port p = (Port) ports[i];
                    if (p == by) throw new IllegalStateException("Source port cannot be transferred");
                    p.check();
                    if (p.started) throw new IllegalStateException("Port is already started");
                }
                End[] ends = new End[n];
                for (int i = 0; i < n; i++) {
                    ((Port) ports[i]).transferred = true;
                    ends[i] = ((Port) ports[i]).end;
                }
                return new Message(data, ends);
            }
        }

        Port[] ports() {
            Port[] all = new Port[ends.length];
            for (int i = 0; i < all.length; i++) all[i] = new Port(ends[i]);
            return all;
        }
    }

    interface Receiver { void message(Message m); }

    /** One end of a channel, held by the app. The other one is the app's too, or is in a page. */
    static final class End {
        private End other;       // the app's
        private Messages web;    // in a page of this one...
        private String frame, name;  // ...where it is called this
        private Receiver receiver;
        private Handler handler;  // null: at once
        private boolean closed;
        private final ArrayDeque<Message> waiting = new ArrayDeque<>();  // for a receiver

        void post(Message m) {
            synchronized (LOCK) {
                if (closed) return;
                if (web != null) web.toPort(this, m);
                else if (other != null) other.arrived(m);
            }
        }

        private void arrived(Message m) {
            synchronized (LOCK) {
                if (closed) return;
                if (receiver == null) waiting.add(m);
                else if (handler == null) receiver.message(m);
                else handler.post(() -> {
                    Receiver r;
                    synchronized (LOCK) { r = closed ? null : receiver; }
                    if (r != null) r.message(m);
                });
            }
        }

        private void receive(Receiver r, Handler h) {
            synchronized (LOCK) {
                receiver = r;
                handler = h;
                while (receiver != null && !waiting.isEmpty()) arrived(waiting.poll());
            }
        }

        private void close() {
            synchronized (LOCK) {
                if (closed) return;
                closed = true;
                waiting.clear();
                if (web != null) {
                    web.ports.remove(name);
                    web.run(frame, "close(" + JSONObject.quote(name) + ")");
                }
            }
        }
    }

    /** What the app has of a port. Once given away, another one stands for its end. */
    static final class Port extends WebMessagePort {
        private final End end;
        private boolean started, transferred;
        Object compat;  // (Compat's handler of it)

        Port(End end) { this.end = end; }

        private void check() {
            if (transferred || end.closed) throw new IllegalStateException("Port is already closed or transferred");
        }

        void post(Object data, WebMessagePort[] ports) {
            synchronized (LOCK) {
                check();
                Message m = Message.of(data, ports, this);
                started = true;
                end.post(m);
            }
        }

        void receive(Receiver r, Handler h) {
            synchronized (LOCK) {
                check();
                started = true;
                end.receive(r, h != null ? h : UI);
            }
        }

        @Override public void postMessage(WebMessage message) { post(message.getData(), message.getPorts()); }

        @Override public void close() {
            synchronized (LOCK) {
                if (transferred) throw new IllegalStateException("Port is already transferred");
                end.close();
            }
        }

        @Override public void setWebMessageCallback(WebMessageCallback callback) { setWebMessageCallback(callback, null); }

        @Override public void setWebMessageCallback(WebMessageCallback callback, Handler handler) {
            receive(callback == null ? null : m -> {
                if (m.data instanceof byte[]) {
                    Log.w(TAG, "a message of bytes, which WebMessage has no place for");
                    return;
                }
                callback.onMessage(this, new WebMessage((String) m.data, m.ends.length == 0 ? null : m.ports()));
            }, handler);
        }
    }

    /** androidx.webkit's WebMessageListener. */
    interface Listener { void message(Message m, Uri origin, boolean mainFrame, Reply reply); }

    /** Answers to one object in one frame's document. */
    final class Reply {
        private final String frame, document, object;
        Object peer;  // (the support library's)

        private Reply(String frame, String document, String object) {
            this.frame = frame;
            this.document = document;
            this.object = object;
        }

        void post(Object data) {
            run(frame, "reply(" + JSONObject.quote(document) + "," + JSONObject.quote(object) + "," + data(data) + ")");
        }
    }

    private static final class Listening {
        final List<String> rules;
        final Listener listener;

        Listening(List<String> rules, Listener listener) {
            this.rules = rules;
            this.listener = listener;
        }
    }

    private final WkWebView web;
    private final Map<String, End> ports = new HashMap<>();  // whose other ends are in the page, by their names
    private final Map<String, Listening> listeners = new LinkedHashMap<>();
    private final Map<String, Reply> replies = new HashMap<>();

    Messages(WkWebView web) { this.web = web; }

    static Port[] channel() {
        End a = new End(), b = new End();
        a.other = b;
        b.other = a;
        return new Port[] {new Port(a), new Port(b)};
    }

    /** postWebMessage. */
    void post(Object data, WebMessagePort[] ports, Uri target) {
        String to = target == null ? "" : target.toString();
        String origin = to.isEmpty() || to.equals("*") ? "*" : origin(to);
        if (origin == null) {
            Log.w(TAG, "postWebMessage: not an origin: " + to);
            return;
        }
        synchronized (LOCK) {
            Message m = Message.of(data, ports, null);
            List<Runnable> after = new ArrayList<>();
            run("", "page(" + data(m.data) + "," + give("", m, after) + "," + JSONObject.quote(origin) + ")");
            for (Runnable r : after) r.run();
        }
    }

    private void toPort(End end, Message m) {
        List<Runnable> after = new ArrayList<>();
        run(end.frame, "post(" + JSONObject.quote(end.name) + "," + data(m.data) + "," + give(end.frame, m, after) + ")");
        for (Runnable r : after) r.run();
    }

    /** The ports of a message go to a frame of the page: the names that they get there. */
    private JSONArray give(String frame, Message m, List<Runnable> after) {
        JSONArray names = new JSONArray();
        for (End e : m.ends) {
            String name = "app." + ++lastPort;
            names.put(name);
            if (e.closed) continue;
            End mine;  // the app's end of the port that the page gets
            if (e.web == null) {
                mine = e.other;
            } else {  // from a page to a page: the app passes on what they say
                mine = new End();
                mine.receiver = e::post;
                e.receiver = mine::post;
                e.handler = null;
            }
            if (mine == null || mine.closed) continue;
            mine.other = null;
            mine.web = this;
            mine.frame = frame;
            mine.name = name;
            ports.put(name, mine);
            for (Message was : e.waiting) after.add(() -> mine.post(was));
            e.waiting.clear();
        }
        return names;
    }

    private static String data(Object data) {
        if (data instanceof byte[]) return "1," + JSONObject.quote(Base64.encodeToString((byte[]) data, Base64.NO_WRAP));
        return data == null ? "2,null" : "0," + script((String) data);
    }

    /** (JSONObject.quote leaves these two, which end a line in scripts.) */
    private static String script(String s) { return JSONObject.quote(s).replace("\u2028", "\\u2028").replace("\u2029", "\\u2029"); }

    private void run(String frame, String call) {
        String script = "window.__andropkg&&__andropkg." + call + ";0";
        if (Looper.myLooper() == Looper.getMainLooper()) web.evaluateIn(frame, script);
        else UI.post(() -> web.evaluateIn(frame, script));
    }

    /** Another page: nothing of the last one's is there any more. */
    void newPage() {
        synchronized (LOCK) { ports.clear(); }
        replies.clear();
    }

    /** From the page: {"port" or "message", document, port's or object's name, type, data, names of ports, frame, origin}. */
    void fromPage(String[] a, boolean mainFrame) {
        Object data = a[3].equals("1") ? Base64.decode(a[4], Base64.DEFAULT) : a[4];
        String frame = a[6];
        Message m;
        End to;
        synchronized (LOCK) {
            String[] names = a[5].isEmpty() ? new String[0] : a[5].split(",");
            End[] ends = new End[names.length];
            for (int i = 0; i < ends.length; i++) {
                ends[i] = new End();
                ends[i].web = this;
                ends[i].frame = frame;
                ends[i].name = names[i];
                ports.put(names[i], ends[i]);
            }
            m = new Message(data, ends);
            to = a[0].equals("port") ? ports.get(a[2]) : null;
        }
        if (a[0].equals("port")) {
            if (to != null) to.arrived(m);
            return;
        }
        Listening l = listeners.get(a[2]);
        if (l == null || !matches(l.rules, a[7])) return;  // (the page is not trusted to have looked)
        Reply r = replies.computeIfAbsent(a[1] + " " + a[2], k -> new Reply(frame, a[1], a[2]));
        l.listener.message(m, Uri.parse(a[7]), mainFrame, r);
    }

    // ---- WebMessageListener -------------------------------------------------------------

    void listen(String object, String[] rules, Listener listener) {
        if (listeners.containsKey(object)) throw new IllegalArgumentException("jsObjectName " + object + " was already added.");
        listeners.put(object, new Listening(rules(rules), listener));
    }

    void unlisten(String object) { listeners.remove(object); }

    /** For every document that starts. */
    void addScripts(List<String> to) {
        for (Map.Entry<String, Listening> e : listeners.entrySet()) {
            to.add("if(window.__andropkg&&__andropkg.match(" + new JSONArray(e.getValue().rules) + "))__andropkg.object("
                    + JSONObject.quote(e.getKey()) + ");");
        }
    }

    // scheme://host[:port], scheme://*.host[:port], scheme:// (another than http and https) or *
    private static final Pattern RULE = Pattern.compile("([a-z][a-z0-9+.-]*)://(\\*\\.)?(\\[[0-9a-f:.]+\\]|[^/:*?#@\\s]*)(?::(\\d{1,5}))?");

    /** The origins that something is for, all of them written the same way. */
    static List<String> rules(String[] rules) {
        List<String> all = new ArrayList<>();
        for (String rule : rules) {
            if (rule.equals("*")) {
                all.add(rule);
                continue;
            }
            Matcher m = RULE.matcher(rule.toLowerCase(Locale.ROOT));
            boolean ok = m.matches();
            if (ok) {
                boolean web = m.group(1).equals("http") || m.group(1).equals("https");
                ok = web ? !m.group(3).isEmpty() : m.group(2) == null && m.group(4) == null;
            }
            if (!ok) throw new IllegalArgumentException("allowedOriginRules " + rule + " is invalid");
            all.add(m.group(1) + "://" + (m.group(2) != null ? "*." : "") + m.group(3) + port(m.group(1), m.group(4)));
        }
        return all;
    }

    private static String port(String scheme, String port) {
        return port == null || port.equals("80") && scheme.equals("http") || port.equals("443") && scheme.equals("https")
                ? "" : ":" + port;
    }

    /** That of a URL, or null. */
    private static String origin(String url) {
        Matcher m = Pattern.compile("([a-z][a-z0-9+.-]*)://(\\[[0-9a-f:.]+\\]|[^/:?#@\\s]*)(?::(\\d{1,5}))?(?:[/?#].*)?").matcher(url.toLowerCase(Locale.ROOT));
        return m.matches() ? m.group(1) + "://" + m.group(2) + port(m.group(1), m.group(3)) : null;
    }

    /** (As PageScripts.MESSAGES' match.) */
    static boolean matches(List<String> rules, String origin) {
        for (String rule : rules) {
            if (rule.equals("*") || rule.equals(origin)) return true;
            int star = rule.indexOf("://*.");
            if (star > 0 && origin.startsWith(rule.substring(0, star + 3)) && origin.endsWith(rule.substring(star + 4))) return true;
        }
        return false;
    }
}
