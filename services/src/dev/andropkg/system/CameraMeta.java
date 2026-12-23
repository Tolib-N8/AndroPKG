package dev.andropkg.system;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.LinkedHashSet;
import java.util.Set;

/**
 * A CameraMetadataNative the way the camera service and HAL see it: raw values by key name (Java's
 * camera2 keys marshal to the same bytes).
 */
final class CameraMeta {
    private static final Class<?> NATIVE = Hidden.cls("android.hardware.camera2.impl.CameraMetadataNative");

    /** The CameraMetadataNative. */
    final Object object;
    private final Set<Integer> written = new LinkedHashSet<>();

    CameraMeta() {
        object = Hidden.newInstance(NATIVE);
    }

    /** A copy of another CameraMetadataNative (or of an empty one, for null). */
    CameraMeta(Object other) {
        if (other == null) {
            object = Hidden.newInstance(NATIVE);
            return;
        }
        try {
            object = NATIVE.getConstructor(NATIVE).newInstance(other);  // (one of two with one argument)
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }

    static int tag(String key) {
        return (Integer) Hidden.callStatic(NATIVE, "getTag", "android." + key);
    }

    /** The tags set through this object, in order. */
    int[] writtenTags() {
        int[] tags = new int[written.size()];
        int i = 0;
        for (int t : written) tags[i++] = t;
        return tags;
    }

    private static ByteBuffer buffer(int size) {
        return ByteBuffer.allocate(size).order(ByteOrder.nativeOrder());
    }

    private CameraMeta put(String key, ByteBuffer b) {
        int tag = tag(key);
        Hidden.call(object, "writeValues", tag, b.array());
        written.add(tag);
        return this;
    }

    CameraMeta bytes(String key, int... values) {
        ByteBuffer b = buffer(values.length);
        for (int v : values) b.put((byte) v);
        return put(key, b);
    }

    CameraMeta ints(String key, int... values) {  // int32 values, or rationals as pairs
        ByteBuffer b = buffer(values.length * 4);
        for (int v : values) b.putInt(v);
        return put(key, b);
    }

    CameraMeta longs(String key, long... values) {
        ByteBuffer b = buffer(values.length * 8);
        for (long v : values) b.putLong(v);
        return put(key, b);
    }

    CameraMeta floats(String key, float... values) {
        ByteBuffer b = buffer(values.length * 4);
        for (float v : values) b.putFloat(v);
        return put(key, b);
    }

    private ByteBuffer get(String key, int size) {
        byte[] v = (byte[]) Hidden.call(object, "readValues", tag(key));
        return v == null || v.length < size ? null : ByteBuffer.wrap(v).order(ByteOrder.nativeOrder());
    }

    int getByte(String key, int ifAbsent) {
        ByteBuffer b = get(key, 1);
        return b == null ? ifAbsent : b.get(0) & 0xff;
    }

    int getInt(String key, int ifAbsent) {
        ByteBuffer b = get(key, 4);
        return b == null ? ifAbsent : b.getInt(0);
    }

    float getFloat(String key, float ifAbsent) {
        ByteBuffer b = get(key, 4);
        return b == null ? ifAbsent : b.getFloat(0);
    }

    /** All the values, or null if there are fewer than `atLeast`. */
    int[] getInts(String key, int atLeast) {
        ByteBuffer b = get(key, atLeast * 4);
        if (b == null) return null;
        int[] v = new int[b.capacity() / 4];
        for (int i = 0; i < v.length; i++) v[i] = b.getInt(i * 4);
        return v;
    }
}
