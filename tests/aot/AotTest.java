import java.lang.ref.WeakReference;
import java.lang.reflect.Method;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLongFieldUpdater;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.AtomicReferenceArray;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Function;

/**
 * What compiled code has to get right, checked against answers that are known or computed another
 * way: every line must read the same interpreted and compiled. "bench" prints times instead.
 *   AotTest [checks [seconds to go on for] | bench]
 */
public class AotTest {
    static final StringBuilder failures = new StringBuilder();
    static int checks;

    static void check(String name, Object got, Object want) {
        checks++;
        boolean ok = got == null ? want == null : got.equals(want);
        System.out.println("check " + name + " = " + got + (ok ? "" : "   WRONG, want " + want));
        if (!ok) failures.append(name).append("; ");
    }

    // ---- fields -------------------------------------------------------------------------
    static class Node {
        Node next;
        Object value;
        boolean z; byte b; char c; short s; int i; long j; float f; double d;
        volatile Node vnext;
        volatile long vj;
        Node(Node next, Object value) { this.next = next; this.value = value; }
    }
    static Node head;
    static volatile Node vhead;
    static String text = "text";
    static long total;

    static int length(Node n) {
        int k = 0;
        while (n != null) { k++; n = n.next; }
        return k;
    }

    static Node reverse(Node n) {
        Node prev = null;
        while (n != null) { Node next = n.next; n.next = prev; prev = n; n = next; }
        return prev;
    }

    static void fields() {
        head = null;
        for (int i = 0; i < 1000; i++) head = new Node(head, "v" + i);
        check("list length", length(head), 1000);
        check("list head", head.value, "v999");
        head = reverse(head);
        check("reversed head", head.value, "v0");
        check("reversed length", length(head), 1000);
        Node n = new Node(null, null);
        n.z = true; n.b = -5; n.c = 'я'; n.s = -3000; n.i = 1 << 30; n.j = 1L << 40; n.f = 1.5f; n.d = -2.25;
        n.vj = -1L; n.vnext = n; vhead = n;
        check("fields", n.z + " " + n.b + " " + n.c + " " + n.s + " " + n.i + " " + n.j + " " + n.f + " " + n.d + " " + n.vj,
              "true -5 я -3000 1073741824 1099511627776 1.5 -2.25 -1");
        check("volatile ref", vhead.vnext == n, true);
        n.vnext = null;
        check("volatile null", vhead.vnext == null, true);
        check("static ref", text + (text == "text"), "texttrue");
        n.value = null;
        check("null field", n.value == null && n.next == null, true);
    }

    // ---- arrays -------------------------------------------------------------------------
    static int sum(int[] a) { int s = 0; for (int x : a) s += x; return s; }
    static long sumBytes(byte[] a) { long s = 0; for (int i = 0; i < a.length; i++) s += a[i] & 0xff; return s; }
    static void add(int[] a, int[] b, int[] out) { for (int i = 0; i < out.length; i++) out[i] = a[i] + b[i] * 3; }
    static double dot(double[] a, double[] b) { double s = 0; for (int i = 0; i < a.length; i++) s += a[i] * b[i]; return s; }
    static String join(Object[] a) { StringBuilder s = new StringBuilder(); for (Object o : a) s.append(o).append(','); return s.toString(); }
    static void put(Object[] a, int i, Object v) { a[i] = v; }

    static void arrays() {
        int[] a = new int[1003], b = new int[1003], c = new int[1003];
        for (int i = 0; i < a.length; i++) { a[i] = i; b[i] = 2 * i; }
        add(a, b, c);
        check("int loop", sum(c), 7 * (1002 * 1003 / 2));
        byte[] bytes = new byte[777];
        Arrays.fill(bytes, (byte) -1);
        check("byte sum", sumBytes(bytes), 777L * 255);
        char[] chars = new char[300];
        for (int i = 0; i < chars.length; i++) chars[i] = (char) (i * 300);
        int cs = 0;
        for (char ch : chars) cs += ch;
        int want = 0;
        for (int i = 0; i < 300; i++) want += (i * 300) & 0xffff;
        check("char array", cs, want);
        short[] shorts = {-1, 2, -3}; long[] longs = {1L << 40, 2, 3}; float[] floats = {1.5f, 2.5f}; boolean[] flags = {true, false};
        check("small arrays", shorts[0] + shorts[2] + " " + (longs[0] + longs[2]) + " " + (floats[0] + floats[1]) + " " + flags[0] + flags[1],
              "-4 1099511627779 4.0 truefalse");
        double[] x = new double[500], y = new double[500];
        for (int i = 0; i < 500; i++) { x[i] = i; y[i] = 2; }
        check("dot", dot(x, y), 2.0 * (499 * 500 / 2));
        Object[] objects = new Object[5];
        for (int i = 0; i < objects.length; i++) objects[i] = i % 2 == 0 ? (Object) ("s" + i) : (Object) Integer.valueOf(i);
        put(objects, 4, null);
        check("object array", join(objects), "s0,1,s2,3,null,");
        String[] strings = new String[2];
        put(strings, 0, "ok");
        String thrown = "none";
        try { put(strings, 1, 5); } catch (ArrayStoreException e) { thrown = "ArrayStoreException"; }
        check("array store", thrown + strings[0] + strings[1], "ArrayStoreExceptionoknull");
        int[][] grid = new int[20][30];
        for (int i = 0; i < 20; i++) for (int j = 0; j < 30; j++) grid[i][j] = i * j;
        int g = 0;
        for (int[] row : grid) for (int v : row) g += v;
        check("grid", g, 190 * 435);
        Object[] copy = new Object[5];
        System.arraycopy(objects, 0, copy, 1, 4);
        check("arraycopy refs", join(copy), "null,s0,1,s2,3,");
        System.arraycopy(copy, 1, copy, 0, 4);
        check("arraycopy overlap", join(copy), "s0,1,s2,3,3,");
        char[] cc = new char[6];
        "hello!".getChars(1, 5, cc, 1);
        System.arraycopy(cc, 1, cc, 0, 4);
        check("chars copied", new String(cc, 0, 4), "ello");
    }

    // ---- calls --------------------------------------------------------------------------
    interface Shape { double area(); default String name() { return "shape"; } }
    static class Square implements Shape {
        double s;
        Square(double s) { this.s = s; }
        public double area() { return s * s; }
        public String toString() { return "Square"; }
    }
    static class Circle implements Shape {
        double r;
        Circle(double r) { this.r = r; }
        public double area() { return 3 * r * r; }
        public String name() { return "circle"; }
        public String toString() { return "Circle"; }
    }
    static class Base { String who() { return "base"; } String twice() { return who() + who(); } }
    static class Derived extends Base { @Override String who() { return "derived(" + super.who() + ")"; } }

    static String many(Object a, int b, Object c, long d, Object e, double f, Object g, Object h, float i, Object j, int k,
            Object l, Object m, long n, Object o) {
        return "" + a + b + c + d + e + f + g + h + i + j + k + l + m + n + o;
    }
    static Object pick(boolean first, Object a, Object b) { return first ? a : b; }
    static Object nothing() { return null; }
    static int fib(int n) { return n < 2 ? n : fib(n - 1) + fib(n - 2); }
    int instance(int x) { return x + hashCode() * 0; }
    static int names(Shape[] s) { return s.length; }

    static void calls() throws Exception {
        Shape[] shapes = {new Square(2), new Circle(1), new Square(3)};
        double area = 0; String names = "";
        for (Shape s : shapes) { area += s.area(); names += s.name() + s; }
        check("interface calls", area + names, "16.0shapeSquarecircleCircleshapeSquare");
        check("super", new Derived().twice(), "derived(base)derived(base)");
        check("many arguments", many("a", 1, "c", 2L, null, 3.5, "g", "h", 4.5f, "j", 5, "l", null, 6L, "o"), "a1c2null3.5gh4.5j5lnull6o");
        check("pick", pick(true, "x", null) + "" + pick(false, "x", null) + nothing(), "xnullnull");
        check("fib", fib(20), 6765);
        Method m = AotTest.class.getDeclaredMethod("pick", boolean.class, Object.class, Object.class);
        check("reflection", m.invoke(null, false, "a", "b"), "b");
        check("reflection null", m.invoke(null, true, null, "b"), null);
        Function<Object, String> f = o -> "<" + o + ">" + names(shapes);
        check("lambda", f.apply(7), "<7>3");
        check("instance", new AotTest().instance(5), 5);
    }

    // ---- types --------------------------------------------------------------------------
    static String kind(Object o) {
        if (o == null) return "null";
        if (o instanceof String) return "string" + ((String) o).length();
        if (o instanceof Number) return o instanceof Integer ? "int" : "number";
        if (o instanceof Shape) return "shape";
        if (o instanceof int[]) return "ints";
        if (o instanceof Object[]) return "objects";
        return o.getClass().getSimpleName();
    }
    static String cast(Object o) {
        try { return ((String) o) + "!"; } catch (ClassCastException e) { return "ClassCastException"; }
    }
    static class Late {
        static int ready;
        static final String VALUE;
        static { ready = 1; VALUE = new StringBuilder("la").append("te").toString(); }
    }
    static void types() {
        check("instanceof", kind(null) + kind("ab") + kind(1) + kind(2.0) + kind(new Square(1)) + kind(new int[1]) + kind(new String[1]) + kind(new Base()),
              "nullstring2intnumbershapeintsobjectsBase");
        check("cast", cast("a") + cast(null) + cast(5), "a!null!ClassCastException");
        check("class", new Derived().getClass().getSuperclass() == Base.class, true);
        check("class init", Late.VALUE + Late.ready, "late1");
    }

    // ---- exceptions ---------------------------------------------------------------------
    static int depth;
    static int deep(int x) { depth++; return deep(x + 1) + 1; }
    static int useAfter(Node n, int[] a, int i, int d) {
        int state = 0;
        Object kept = n;
        try {
            state = 1;
            int l = n.i;
            state = 2;
            int v = a[i];
            state = 3;
            return l + v / d;
        } catch (NullPointerException e) {
            return -state;
        } catch (ArrayIndexOutOfBoundsException e) {
            return -10 - state - (kept == n ? 0 : 1);
        } catch (ArithmeticException e) {
            return -20 - state;
        } finally {
            total += state;
        }
    }
    static void exceptions() {
        Node n = new Node(null, null); n.i = 5;
        int[] a = {10, 20};
        check("no exception", useAfter(n, a, 1, 2), 15);
        check("null", useAfter(null, a, 1, 2), -1);
        check("null array", useAfter(n, null, 1, 2), -2);
        check("bounds", useAfter(n, a, 2, 2) + " " + useAfter(n, a, -1, 2), "-12 -12");
        check("zero", useAfter(n, a, 0, 0), -23);
        check("finally", total, 13L);
        String nulls = "";
        try { nulls += ((Node) nothing()).next; } catch (NullPointerException e) { nulls += "a"; }
        try { ((Node) nothing()).value = "x"; } catch (NullPointerException e) { nulls += "b"; }
        try { nulls += ((int[]) nothing()).length; } catch (NullPointerException e) { nulls += "c"; }
        try { ((Object[]) nothing())[0] = "x"; } catch (NullPointerException e) { nulls += "d"; }
        try { nulls += ((Shape) nothing()).area(); } catch (NullPointerException e) { nulls += "e"; }
        try { nulls += ((Base) nothing()).who(); } catch (NullPointerException e) { nulls += "f"; }
        try { synchronized (nothing()) { nulls += "!"; } } catch (NullPointerException e) { nulls += "g"; }
        try { throw (RuntimeException) nothing(); } catch (NullPointerException e) { nulls += "h"; }
        try { nulls += ((String) nothing()).length(); } catch (NullPointerException e) { nulls += "i"; }
        try { nulls += ((Node) nothing()).vnext; } catch (NullPointerException e) { nulls += "j"; }
        check("null everywhere", nulls, "abcdefghij");
        String over = "none";
        try { deep(0); } catch (StackOverflowError e) { over = "StackOverflowError"; }
        check("stack overflow", over + (depth > 1000), "StackOverflowErrortrue");
        try {
            throw new IllegalStateException("thrown", new RuntimeException("cause"));
        } catch (IllegalStateException e) {
            check("thrown", e.getMessage() + e.getCause().getMessage() + e.getStackTrace()[0].getMethodName(), "throwncauseexceptions");
        }
        String size = "none";
        try { size += new int[Integer.valueOf(-1)].length; } catch (NegativeArraySizeException e) { size = "negative"; }
        check("negative size", size, "negative");
    }

    // ---- numbers ------------------------------------------------------------------------
    static int packed(int x) {
        switch (x) {
            case 1: return 10; case 2: return 20; case 3: return 30; case 4: return 40;
            case 5: return 50; case 6: return 60; case 7: return 70; case 8: return 80;
            default: return -1;
        }
    }
    static int sparse(int x) {
        switch (x) { case -1000: return 1; case 0: return 2; case 77: return 3; case 100000: return 4; default: return 5; }
    }
    static int words(String s) {
        switch (s) { case "one": return 1; case "two": return 2; case "три": return 3; default: return 0; }
    }
    static int one(int x) { return x; }
    static void numbers() {
        int p = 0; for (int i = 0; i < 10; i++) p = p * 3 + packed(i);
        check("packed switch", p, 127796);
        check("sparse switch", "" + sparse(-1000) + sparse(0) + sparse(77) + sparse(100000) + sparse(9), "12345");
        check("string switch", "" + words("one") + words("two") + words("три") + words("four"), "1230");
        long h = 7; int k = 1;
        for (int i = 1; i < 200; i++) {
            h = h * 31 + (h >>> 7) - (h << 3) + (h ^ i);
            k = k * 17 + (k >> 3) - (k >>> 5) % i;
            h = Long.rotateLeft(h, i) / 3 + k % 7;
        }
        check("integers", h + " " + k, Exact.integers());
        double d = 0; float f = 0;
        for (int i = 1; i < 100; i++) { d += Math.sqrt(i) / i + Math.floor(d) - Math.ceil(d / 2) + Math.abs(-d) * 1e-3; f += i / 3f; }
        check("doubles", d == d && d > 0 && f > 1649 && f < 1651, true);
        check("conversions", (int) 3.99e10 + " " + (long) -2.5 + " " + (int) Double.NaN + " " + (byte) one(300) + " " + (char) one(65) + " " + (short) one(70000) + " " + (float) (1L << 53) + " " + Math.round(2.5) + " " + Math.round(-2.5f),
              "2147483647 -2 0 44 A 4464 9.0071993E15 3 -2");
        check("minmax", Math.max(-0.0, 0.0) + " " + Math.min(-0.0, 0.0) + " " + Math.max(3, -4) + " " + Math.min(3L, -4L) + " " + Math.max(Double.NaN, 1), "0.0 -0.0 3 -4 NaN");
        check("bits", Integer.bitCount(one(0xf0f0)) + " " + Long.numberOfLeadingZeros(one(1)) + " " + Integer.numberOfTrailingZeros(one(8)) + " " + Integer.reverse(one(1)) + " " + Long.reverseBytes(one(1)) + " " + Integer.highestOneBit(one(100)) + " " + Double.doubleToRawLongBits(1.0) + " " + Float.intBitsToFloat(one(0x3fc00000)),
              "8 63 3 -2147483648 72057594037927936 64 4607182418800017408 1.5");
        check("boxes", (Integer.valueOf(100) == Integer.valueOf(100)) + " " + Integer.valueOf(100000).equals(100000) + " " + (Integer.valueOf(127).intValue() + Long.valueOf(5)), "true true 132");
        check("division", (one(-7) / 2) + " " + (one(-7) % 3) + " " + Math.floorMod(-7, 3) + " " + (Integer.MIN_VALUE / one(-1)) + " " + (100 / one(7)) + " " + (Long.MIN_VALUE % one(-1)), "-3 -1 2 -2147483648 14 0");
    }
    /** The "integers" sums with BigInteger, so that a compiler can't agree with itself. */
    static class Exact {
        static final BigInteger M64 = BigInteger.ONE.shiftLeft(64), M32 = BigInteger.ONE.shiftLeft(32);
        static BigInteger b(long x) { return BigInteger.valueOf(x); }
        static BigInteger wrap(BigInteger x, BigInteger mod) {
            x = x.mod(mod);
            return x.compareTo(mod.shiftRight(1)) >= 0 ? x.subtract(mod) : x;
        }
        static String integers() {
            BigInteger h = b(7), k = b(1);
            for (int i = 1; i < 200; i++) {
                h = wrap(h.multiply(b(31)).add(h.mod(M64).shiftRight(7)).subtract(h.shiftLeft(3)).add(h.xor(b(i))), M64);
                k = wrap(k.multiply(b(17)).add(k.shiftRight(3)).subtract(k.mod(M32).shiftRight(5).remainder(b(i))), M32);
                BigInteger u = h.mod(M64);
                int r = i & 63;
                h = wrap(wrap(u.shiftLeft(r).or(u.shiftRight(64 - r)), M64).divide(b(3)).add(k.remainder(b(7))), M64);
            }
            return h + " " + k;
        }
    }

    // ---- strings ------------------------------------------------------------------------
    static void strings() {
        String latin = "The quick brown fox", wide = "Быстрая лиса";
        int h = 0; for (int i = 0; i < latin.length(); i++) h = h * 31 + latin.charAt(i);
        check("hash", h, latin.hashCode());
        h = 0; for (int i = 0; i < wide.length(); i++) h = h * 31 + wide.charAt(i);
        check("wide hash", h, wide.hashCode());
        check("equals", latin.equals(new String("The quick brown fox")) + " " + latin.equals("The quick brown foy") + " " + wide.equals(new StringBuilder("Быстрая ").append("лиса").toString()) + " " + latin.equals(nothing()) + " " + latin.equals((Object) 5) + " " + "".equals(new String()),
              "true false true false false true");
        check("compare", Integer.signum("abc".compareTo("abd")) + " " + Integer.signum(wide.compareTo(latin)) + " " + "abc".compareTo("ab") + " " + Integer.signum(latin.compareTo(wide)) + " " + wide.compareTo(wide), "-1 1 1 -1 0");
        check("indexOf", latin.indexOf('q') + " " + latin.indexOf('z') + " " + wide.indexOf('л') + " " + latin.indexOf("brown") + " " + latin.indexOf('o', 13) + " " + wide.indexOf("лиса", 2), "4 -1 8 10 17 8");
        String s = ""; for (int i = 0; i < 20; i++) s = s + i + (char) ('а' + i);
        check("concat", s.length() + s.substring(0, 6), "500а1б2в");
        check("builder", new StringBuilder().append(1).append('x').append("y").append(2L).append(nothing()).append(1.5).append(true).reverse().toString(), "eurt5.1llun2yx1");
        check("intern", ("a" + one(1)).intern() == "a1", true);
        check("format", String.format("%05d|%s|%.2f", 42, wide, 1.5), "00042|Быстрая лиса|1.50");
        check("bytes", wide.getBytes(java.nio.charset.StandardCharsets.UTF_8).length + new String(new byte[] {72, 105}, java.nio.charset.StandardCharsets.US_ASCII), "23Hi");
        check("empty", "".isEmpty() + "" + latin.isEmpty() + wide.toUpperCase().charAt(1), "truefalseЫ");
    }

    // ---- threads and atomics ------------------------------------------------------------
    static int inClass, inBlock;
    static final Object lock = new Object();
    volatile long updated;
    static synchronized void inc() { inClass++; }
    static void threads() throws Exception {
        final AtomicInteger n = new AtomicInteger();
        final AtomicReference<Node> top = new AtomicReference<>();
        final ReentrantLock rl = new ReentrantLock();
        final int[] plain = new int[1];
        final AotTest self = new AotTest();
        final AtomicLongFieldUpdater<AotTest> up = AtomicLongFieldUpdater.newUpdater(AotTest.class, "updated");
        final AtomicReferenceArray<String> slots = new AtomicReferenceArray<>(4);
        Thread[] ts = new Thread[4];
        for (int t = 0; t < ts.length; t++) {
            final int id = t;
            ts[t] = new Thread(() -> {
                for (int i = 0; i < 5000; i++) {
                    n.incrementAndGet();
                    inc();
                    synchronized (lock) { inBlock++; }
                    rl.lock();
                    try { plain[0]++; } finally { rl.unlock(); }
                    Node mine = new Node(null, i), old;
                    do { old = top.get(); mine.next = old; } while (!top.compareAndSet(old, mine));
                    up.addAndGet(self, 2);
                    slots.set(id, "s" + i);
                }
            });
            ts[t].start();
        }
        for (Thread t : ts) t.join();
        check("atomics", n.get() + " " + plain[0] + " " + self.updated + " " + length(top.get()), "20000 20000 40000 20000");
        check("synchronized", inClass + " " + inBlock, "20000 20000");
        check("slots", slots.get(0) + slots.get(3) + slots.getAndSet(1, null) + slots.get(1), "s4999s4999s4999null");
        AtomicReference<String> r = new AtomicReference<>("a");
        check("swap", r.getAndSet("b") + r.get() + r.compareAndSet("a", "c") + r.compareAndSet("b", null) + r.get(), "abfalsetruenull");
    }

    // ---- garbage collection while references live in registers and on the stack ------------
    static Object[] garbage = new Object[64];
    static Node churn(int n, Node keep) {
        Node a = new Node(keep, "a"), b = new Node(a, "b"), c = new Node(b, "c"), d = new Node(c, "d");
        for (int i = 0; i < n; i++) {
            garbage[i & 63] = new byte[(i & 1023) + 16];
            Node e = new Node(d, Integer.valueOf(i + 1000));
            if ((i & 7) == 0) {
                a = new Node(a.next, a.value); b = new Node(a, b.value); c = new Node(b, c.value); d = new Node(c, d.value);
            }
            if (e.next != d && (i & 7) != 0) throw new IllegalStateException("moved");
        }
        return new Node(d, "e");
    }
    static String values(Node n) {
        StringBuilder s = new StringBuilder();
        while (n != null) { s.append(n.value); n = n.next; }
        return s.toString();
    }
    static WeakReference<Object> weak() { return new WeakReference<>(new byte[1000]); }
    static void collection() {
        check("churn", values(churn(200000, new Node(null, "k"))), "edcbak");
        Map<String, List<Integer>> map = new HashMap<>();
        for (int i = 0; i < 20000; i++) map.computeIfAbsent("k" + i % 100, k -> new ArrayList<>()).add(i);
        long s = 0;
        for (Map.Entry<String, List<Integer>> e : map.entrySet()) for (int v : e.getValue()) s += v;
        check("map", map.size() + " " + s, "100 199990000");
        TreeMap<String, Integer> tree = new TreeMap<>();
        for (int i = 0; i < 500; i++) tree.put("n" + (i * 7919) % 500, i);
        StringBuilder b = new StringBuilder();
        Iterator<String> it = tree.keySet().iterator();
        for (int i = 0; i < 4; i++) b.append(it.next()).append(' ');
        check("tree", tree.size() + b.toString(), "500n0 n1 n10 n100 ");
        List<String> l = new ArrayList<>();
        for (int i = 0; i < 3000; i++) l.add("x" + (i * 31) % 3000);
        Collections.sort(l, (x, y) -> Integer.parseInt(x.substring(1)) - Integer.parseInt(y.substring(1)));
        check("sort", l.get(0) + l.get(1500) + l.get(2999), "x0x1500x2999");
        WeakReference<Object> weak = weak();
        String strong = "s" + one(3);
        WeakReference<String> kept = new WeakReference<>(strong);
        System.gc(); System.runFinalization(); System.gc();
        check("weak", (weak.get() == null) + " " + (kept.get() == strong), "true true");
        check("clone", new int[] {1, 2, 3}.clone()[2] + new String[] {"p", "q"}.clone()[1], "3q");
    }

    // ---- times --------------------------------------------------------------------------
    interface Work { long run(); }
    static void bench(String name, Work w) {
        w.run();
        long best = Long.MAX_VALUE, result = 0;
        for (int i = 0; i < 5; i++) {
            long t = System.nanoTime();
            result = w.run();
            best = Math.min(best, System.nanoTime() - t);
        }
        System.out.println(String.format("bench %-14s %9.2f ms  (%d)", name, best / 1e6, result));
    }
    static void benches() {
        bench("fib", () -> fib(27));
        final int[] a = new int[100000], b = new int[100000], c = new int[100000];
        for (int i = 0; i < a.length; i++) { a[i] = i; b[i] = i ^ 5; }
        bench("int arrays", () -> { for (int k = 0; k < 10; k++) add(a, b, c); return sum(c); });
        bench("sieve", () -> sieve(new boolean[300000]));
        Node l = null; for (int i = 0; i < 100000; i++) l = new Node(l, null);
        final Node list = l;
        bench("list walk", () -> { long s = 0; for (int k = 0; k < 10; k++) s += length(list); return s; });
        bench("objects", () -> { Node n = null; for (int i = 0; i < 300000; i++) n = new Node((i & 15) == 0 ? null : n, null); return length(n); });
        final Shape[] shapes = {new Square(2), new Circle(1), new Square(3)};
        bench("virtual calls", () -> { double s = 0; for (int i = 0; i < 1000000; i++) s += shapes[i % 3].area(); return (long) s; });
        bench("strings", () -> { int n = 0; for (int i = 0; i < 20000; i++) n += ("item " + i + ", " + (i * 7)).hashCode() & 7; return n; });
        bench("hash map", () -> { HashMap<Integer, Integer> m = new HashMap<>(); for (int i = 0; i < 60000; i++) m.merge(i % 5000, 1, Integer::sum); return m.size(); });
        final double[] x = new double[200000]; Arrays.fill(x, 1.5);
        bench("doubles", () -> { double s = 0; for (int k = 0; k < 5; k++) s += dot(x, x); return (long) s; });
        bench("sort", () -> {
            int[] v = new int[60000]; long r = 1;
            for (int i = 0; i < v.length; i++) { r = r * 1103515245 + 12345; v[i] = (int) (r >> 8); }
            quick(v, 0, v.length - 1);
            for (int i = 1; i < v.length; i++) if (v[i - 1] > v[i]) return -1;
            return v.length;
        });
    }
    static int sieve(boolean[] no) {
        int n = 0;
        for (int i = 2; i < no.length; i++) if (!no[i]) { n++; for (int j = i + i; j < no.length; j += i) no[j] = true; }
        return n;
    }
    static void quick(int[] a, int lo, int hi) {
        while (lo < hi) {
            int p = a[(lo + hi) >>> 1], i = lo, j = hi;
            while (i <= j) {
                while (a[i] < p) i++;
                while (a[j] > p) j--;
                if (i <= j) { int t = a[i]; a[i++] = a[j]; a[j--] = t; }
            }
            if (j - lo < hi - i) { quick(a, lo, j); lo = i; } else { quick(a, i, hi); hi = j; }
        }
    }

    public static void main(String[] args) throws Exception {
        if (args.length > 0 && args[0].equals("bench")) {
            benches();
            System.out.println("aot bench done");
            return;
        }
        long end = System.currentTimeMillis() + (args.length > 1 ? Integer.parseInt(args[1]) * 1000L : 0);
        do {
            total = 0; depth = 0; inClass = 0; inBlock = 0;
            fields(); arrays(); calls(); types(); exceptions(); numbers(); strings(); threads(); collection();
        } while (System.currentTimeMillis() < end);
        System.out.println(failures.length() == 0 ? "aot ok: " + checks + " checks" : "aot FAILED: " + failures);
    }
}
