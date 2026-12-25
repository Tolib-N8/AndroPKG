import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Random;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * The garbage collector under load: threads that allocate and drop objects of all sizes while the app
 * goes to the background and comes back, which is when free memory is given back to iOS. New memory has
 * to be zero, and what is still referenced has to stay as it was.
 *   GcTest [seconds]
 */
public class GcTest {
    static volatile boolean stop;
    static final AtomicInteger errors = new AtomicInteger();
    static final AtomicLong allocated = new AtomicLong();

    static void fail(String what) {
        if (errors.incrementAndGet() < 10) System.out.println("gc FAIL " + what);
    }

    static final class Node {
        final Node next;
        final byte[] data;
        final int seed;
        Object zero;  // (never set)

        Node(Node next, int size, int seed) {
            if (zero != null) fail("a new object's field is not null");
            this.next = next;
            this.seed = seed;
            data = new byte[size];
            for (byte b : data) if (b != 0) { fail("a new array of " + size + " is not zero"); break; }
            for (int i = 0; i < size; i++) data[i] = (byte) (seed + i | 1);
            allocated.addAndGet(size);
        }

        boolean good() {
            for (int i = 0; i < data.length; i++) if (data[i] != (byte) (seed + i | 1)) return false;
            return true;
        }
    }

    /** Mostly small, some of a few pages, a few larger than a region (256 KB). */
    static int size(Random r) {
        int kind = r.nextInt(1000);
        return kind < 950 ? r.nextInt(200) : kind < 995 ? r.nextInt(20000) : kind < 999 ? r.nextInt(200000) : r.nextInt(1500000);
    }

    static void work(int thread) {
        Random r = new Random(thread);
        Node[] kept = new Node[2000];
        while (!stop) {
            // A burst: a chain of objects of which few stay.
            Node chain = null;
            int length = r.nextInt(3000);
            for (int i = 0; i < length; i++) chain = new Node(chain, size(r), r.nextInt());
            for (Node n = chain; n != null; n = n.next) {
                if (!n.good()) fail("a chained object has changed");
                if (r.nextInt(100) == 0) kept[r.nextInt(kept.length)] = new Node(null, n.data.length, n.seed);
            }
            // Large arrays of references.
            Object[] refs = new Object[r.nextInt(200000)];
            for (Object o : refs) if (o != null) { fail("a new reference is not null"); break; }
            for (int i = 0; i < refs.length; i += 64) refs[i] = chain;
            for (int i = 0; i < 50; i++) {
                Node n = kept[r.nextInt(kept.length)];
                if (n != null && !n.good()) fail("a kept object has changed");
            }
        }
        for (Node n : kept) if (n != null && !n.good()) fail("a kept object has changed (end)");
    }

    public static void main(String[] args) throws Exception {
        int seconds = args.length > 0 ? Integer.parseInt(args[0]) : 5;
        ArrayList<Thread> threads = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            int n = i;
            Thread t = new Thread(() -> work(n));
            t.start();
            threads.add(t);
        }
        // VMRuntime.updateProcessState (0: in the foreground, 1: not).
        Class<?> vm = Class.forName("dalvik.system.VMRuntime");
        Object runtime = vm.getMethod("getRuntime").invoke(null);
        Method state = vm.getMethod("updateProcessState", int.class);
        long end = System.nanoTime() + seconds * 1000000000L;
        int switches = 0;
        for (Random r = new Random(7); System.nanoTime() < end; switches++) {
            state.invoke(runtime, switches & 1 ^ 1);
            Thread.sleep(r.nextInt(120));
        }
        state.invoke(runtime, 0);
        stop = true;
        for (Thread t : threads) t.join();
        Object collections = Class.forName("dalvik.system.VMDebug").getMethod("getRuntimeStat", String.class)
                .invoke(null, "art.gc.gc-count");
        System.out.println("gc " + (allocated.get() >> 20) + " MB allocated, " + switches + " switches, " + collections
                + " collections, " + errors + " errors");
        System.out.println(errors.get() == 0 ? "gc ok" : "gc FAILED");
    }
}
