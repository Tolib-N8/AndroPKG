package dev.andropkg.test.platform;

import android.app.Activity;
import android.graphics.Bitmap;
import android.media.FaceDetector;
import android.net.DnsResolver;
import android.os.Bundle;
import android.os.CancellationSignal;
import android.os.MemoryFile;
import android.os.Parcel;
import android.os.SharedMemory;
import android.system.OsConstants;
import android.util.Log;
import java.io.InputStream;
import java.net.InetAddress;
import java.nio.ByteBuffer;
import java.util.List;

/** Memory with a descriptor (SharedMemory, MemoryFile), DnsResolver's questions, FaceDetector. */
final class Memory {
    private Memory() {}

    private static void say(String s) { Log.i(MainActivity.TAG, "[platform] " + s); }

    static void run(Activity a) {
        try {
            shared();
        } catch (Exception e) {
            Log.w(MainActivity.TAG, "[platform] shared memory failed", e);
        }
        try {
            MemoryFile file = new MemoryFile("test", 5000);
            file.writeBytes(new byte[] {1, 2, 3, 4}, 1, 4000, 3);
            byte[] back = new byte[4];
            int n = file.readBytes(back, 4000, 0, 4);
            InputStream in = file.getInputStream();
            long skipped = in.skip(4001);
            say("memory file " + file.length() + " read " + n + " " + back[0] + back[1] + back[2] + back[3] + " stream " + skipped
                    + " " + in.read() + " purged " + file.allowPurging(true));
            file.close();
        } catch (Exception e) {
            Log.w(MainActivity.TAG, "[platform] memory file failed", e);
        }
        Bitmap grey = Bitmap.createBitmap(320, 240, Bitmap.Config.RGB_565);
        grey.eraseColor(0xff808080);
        FaceDetector.Face[] faces = new FaceDetector.Face[3];
        long t = System.nanoTime();
        int n = new FaceDetector(320, 240, 3).findFaces(grey, faces);
        say("faces in grey " + n + " " + faces[0]);
        Log.i(MainActivity.TAG, "(in " + (System.nanoTime() - t) / 1000000 + " ms)");
        dns();
    }

    private static void shared() throws Exception {
        SharedMemory m = SharedMemory.create("andropkg", 10000);
        ByteBuffer w = m.mapReadWrite();
        w.putInt(5000, 0xcafe);
        // To a service, or into a Bundle for one: the same memory at the other end.
        Bundle b = new Bundle();
        b.putParcelable("m", m);
        Parcel p = Parcel.obtain();
        b.writeToParcel(p, 0);
        p.setDataPosition(0);
        SharedMemory other = p.readBundle(Memory.class.getClassLoader()).getParcelable("m", SharedMemory.class);
        p.recycle();
        ByteBuffer r = other.mapReadOnly();
        w.putInt(5004, 0xbeef);
        String s = Integer.toHexString(r.getInt(5000)) + Integer.toHexString(r.getInt(5004)) + " " + other.getSize();
        boolean readOnly = r.isReadOnly(), protectedNow = m.setProtect(OsConstants.PROT_READ);
        SharedMemory.unmap(w);
        SharedMemory.unmap(r);
        m.close();
        other.close();
        try {
            m.getSize();
            s += " open";
        } catch (IllegalStateException e) {
            s += " closed";
        }
        say("shared memory " + s + " " + readOnly + protectedNow);
    }

    /** With and without a network: an answer or an error, and none of what was cancelled. */
    private static void dns() {
        DnsResolver dns = DnsResolver.getInstance();
        CancellationSignal cancel = new CancellationSignal();
        for (String name : new String[] {"example.com", "no-such-name.invalid", "cancelled.example.com"}) {
            dns.query(null, name, DnsResolver.FLAG_EMPTY, Runnable::run, name.startsWith("c") ? cancel : null, new DnsResolver.Callback<List<InetAddress>>() {
                @Override
                public void onAnswer(List<InetAddress> addresses, int code) {
                    say("dns " + name + " answered, " + (addresses.isEmpty() ? "nothing" : "addresses") + " code " + code);
                    Log.i(MainActivity.TAG, "(" + addresses + ")");
                }

                @Override
                public void onError(DnsResolver.DnsException e) { say("dns " + name + " failed: " + e.code + " " + e.getCause()); }
            });
        }
        cancel.cancel();
        byte[] question = {0x12, 0x34, 1, 0, 0, 1, 0, 0, 0, 0, 0, 0, 7, 'e', 'x', 'a', 'm', 'p', 'l', 'e', 3, 'c', 'o', 'm', 0, 0, 1, 0, 1};
        dns.rawQuery(null, question, DnsResolver.FLAG_EMPTY, Runnable::run, null, new DnsResolver.Callback<byte[]>() {
            @Override
            public void onAnswer(byte[] answer, int code) {
                say("dns raw answered " + (answer.length > question.length && answer[0] == 0x12 && answer[1] == 0x34) + " code " + code);
            }

            @Override
            public void onError(DnsResolver.DnsException e) { say("dns raw failed: " + e.code + " " + e.getCause()); }
        });
    }
}
