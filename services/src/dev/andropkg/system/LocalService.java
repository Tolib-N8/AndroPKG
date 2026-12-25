package dev.andropkg.system;

import android.os.Binder;
import android.os.IBinder;
import android.os.IInterface;
import android.util.Log;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.HashSet;
import java.util.Set;

/**
 * An in-process system service. There is no binder driver: the IBinder handed to the framework
 * answers queryLocalInterface() with a dynamic proxy of the AIDL interface, so callers talk to
 * the implementation directly (exactly what happens for same-process binder calls on Android).
 *
 * Methods the implementation defines (same name and arity) are called on it; everything else
 * returns a neutral default and is logged once, which shows what an app actually needs.
 */
final class LocalService {
    private static final String TAG = "andropkg-svc";

    private LocalService() {}

    static final class LocalBinder extends Binder {
        final String descriptor;
        IInterface iface;

        LocalBinder(String descriptor) {
            this.descriptor = descriptor;
        }

        @Override
        public IInterface queryLocalInterface(String d) {
            return descriptor.equals(d) ? iface : null;
        }

        @Override
        public String getInterfaceDescriptor() {
            return descriptor;
        }

        /**
         * A raw transaction (IBinder.transact with a Parcel the caller wrote, as AIDL's Stub.Proxy
         * does): native code does this to reach system services without going through Java
         * objects it could not trust (MangaLib's integrity check asks the package manager for
         * its signatures this way). The code names the method (Stub.TRANSACTION_<name>); the
         * arguments are read by their types, the result written as AIDL's Stub would.
         */
        @Override
        protected boolean onTransact(int code, android.os.Parcel data, android.os.Parcel reply, int flags)
                throws android.os.RemoteException {
            Method m = transactionMethod(code);
            if (m == null) return super.onTransact(code, data, reply, flags);
            Object[] args;
            try {
                data.enforceInterface(descriptor);
                Class<?>[] types = m.getParameterTypes();
                args = new Object[types.length];
                for (int i = 0; i < types.length; i++) args[i] = read(data, types[i]);
            } catch (UnsupportedOperationException e) {
                Log.w(TAG, descriptor + " transaction " + m.getName() + ": " + e.getMessage());
                return false;
            }
            try {
                Object r = m.invoke(iface, args);
                if (reply != null) {
                    reply.writeNoException();
                    write(reply, m.getReturnType(), r);
                }
            } catch (java.lang.reflect.InvocationTargetException e) {
                Throwable t = e.getCause();
                if (reply != null && t instanceof Exception) reply.writeException((Exception) t);
                else throw new RuntimeException(t);
            } catch (ReflectiveOperationException e) {
                throw new RuntimeException(e);
            }
            return true;
        }

        private java.util.Map<Integer, Method> transactions;

        private synchronized Method transactionMethod(int code) {
            if (transactions == null) {
                transactions = new java.util.HashMap<>();
                try {
                    Class<?> stub = Class.forName(descriptor + "$Stub", false, iface.getClass().getClassLoader());
                    Class<?> itf = Class.forName(descriptor, false, iface.getClass().getClassLoader());
                    for (java.lang.reflect.Field f : stub.getDeclaredFields()) {
                        if (!f.getName().startsWith("TRANSACTION_") || f.getType() != int.class) continue;
                        f.setAccessible(true);
                        String name = f.getName().substring(12);
                        for (Method m : itf.getMethods()) {
                            if (m.getName().equals(name)) transactions.put(f.getInt(null), m);
                        }
                    }
                } catch (ReflectiveOperationException e) {
                    Log.w(TAG, "no transaction codes for " + descriptor, e);
                }
            }
            return transactions.get(code);
        }

        private static Object read(android.os.Parcel p, Class<?> t) {
            if (t == String.class) return p.readString();
            if (t == int.class) return p.readInt();
            if (t == long.class) return p.readLong();
            if (t == boolean.class) return p.readBoolean();
            if (t == float.class) return p.readFloat();
            if (t == double.class) return p.readDouble();
            if (t == byte[].class) return p.createByteArray();
            if (t == int[].class) return p.createIntArray();
            if (t == String[].class) return p.createStringArray();
            if (t == IBinder.class) return p.readStrongBinder();
            if (android.os.Parcelable.class.isAssignableFrom(t)) {
                try {
                    java.lang.reflect.Field f = t.getField("CREATOR");
                    return p.readTypedObject((android.os.Parcelable.Creator<?>) f.get(null));
                } catch (ReflectiveOperationException e) {
                    throw new UnsupportedOperationException("no CREATOR in " + t.getName());
                }
            }
            if (IInterface.class.isAssignableFrom(t)) {
                IBinder b = p.readStrongBinder();
                return b == null ? null : Hidden.callStatic(Hidden.cls(t.getName() + "$Stub"), "asInterface", b);
            }
            throw new UnsupportedOperationException("argument type " + t.getName());
        }

        private static void write(android.os.Parcel p, Class<?> t, Object v) {
            if (t == void.class) return;
            if (t == String.class) p.writeString((String) v);
            else if (t == int.class) p.writeInt((Integer) v);
            else if (t == long.class) p.writeLong((Long) v);
            else if (t == boolean.class) p.writeBoolean((Boolean) v);
            else if (t == float.class) p.writeFloat((Float) v);
            else if (t == double.class) p.writeDouble((Double) v);
            else if (t == byte[].class) p.writeByteArray((byte[]) v);
            else if (t == int[].class) p.writeIntArray((int[]) v);
            else if (t == String[].class) p.writeStringArray((String[]) v);
            else if (t == IBinder.class) p.writeStrongBinder((IBinder) v);
            else if (IInterface.class.isAssignableFrom(t)) p.writeStrongBinder(v == null ? null : ((IInterface) v).asBinder());
            else if (android.os.Parcelable.class.isAssignableFrom(t) || v instanceof android.os.Parcelable) {
                p.writeTypedObject((android.os.Parcelable) v, android.os.Parcelable.PARCELABLE_WRITE_RETURN_VALUE);
            } else {
                throw new UnsupportedOperationException("result type " + t.getName());
            }
        }
    }

    /** Returns the IBinder for `aidlInterface` backed by `impl`. */
    static LocalBinder create(String aidlInterface, Object impl) {
        Class<?> iface = Hidden.cls(aidlInterface);
        LocalBinder binder = new LocalBinder(aidlInterface);
        Set<String> reported = new HashSet<>();
        String shortName = aidlInterface.substring(aidlInterface.lastIndexOf('.') + 1);
        binder.iface = (IInterface) Proxy.newProxyInstance(iface.getClassLoader(), new Class<?>[] {iface},
                (proxy, method, args) -> {
                    String name = method.getName();
                    int arity = args == null ? 0 : args.length;
                    if (name.equals("asBinder") && arity == 0) return binder;
                    if (method.getDeclaringClass() == Object.class) {
                        if (name.equals("hashCode")) return System.identityHashCode(proxy);
                        if (name.equals("equals")) return proxy == args[0];
                        if (name.equals("toString")) return "andropkg:" + shortName;
                    }
                    Method m = find(impl.getClass(), name, arity);
                    // (A one-argument call must not land on the Object[] form below as if it
                    // were the argument: that form always gets all the arguments.)
                    if (m != null && m.getParameterCount() == 1 && m.getParameterTypes()[0] == Object[].class) {
                        m = null;
                    }
                    if (m != null) {
                        // Checked exceptions the AIDL method declares (FileNotFoundException from
                        // IContentProvider.openFile, ...) reach the caller as themselves.
                        try {
                            m.setAccessible(true);
                            return m.invoke(impl, args == null ? new Object[0] : args);
                        } catch (java.lang.reflect.InvocationTargetException e) {
                            throw e.getCause();
                        }
                    }
                    // An implementation can take any signature of a method as (Object[] args).
                    Method any = findVarargs(impl.getClass(), name);
                    if (any != null) return Hidden.invoke(any, impl, (Object) (args == null ? new Object[0] : args));
                    if (reported.add(name + "/" + arity)) Log.w(TAG, shortName + "." + name + "() -> default");
                    replyToResultReceivers(args);
                    Class<?> ret = method.getReturnType();
                    if (isNestedDefault(ret.getName())) {
                        // A sub-service the caller dereferences without a null check (NsdManager's
                        // connect() -> INsdServiceConnector): defaults all the way down. Other
                        // callers (ImeTracker, ...) handle a null service and must get one, since
                        // a default proxy's null results break them further in.
                        return create(ret.getName(), new Object()).iface;
                    }
                    return Hidden.defaultValue(ret);
                });
        return binder;
    }

    /**
     * Callers often block until the service answers through an IResultReceiver (e.g.
     * SyncResultReceiver with a 5 s timeout), or, for Bluetooth, a SynchronousResultReceiver of
     * the module's own, or an AndroidFuture. An unimplemented method answers "no result".
     */
    private static void replyToResultReceivers(Object[] args) {
        if (args == null) return;
        for (Object a : args) {
            if (a != null && a.getClass().getName().endsWith(".modules.utils.SynchronousResultReceiver")) {
                Hidden.call(a, "send", (Object) null);
                continue;
            }
            // (Its result is awaited without end.)
            if (a != null && a.getClass().getName().endsWith(".internal.infra.AndroidFuture")) {
                Hidden.call(a, "complete", (Object) null);
                continue;
            }
            // (ContentResolver.getType of a provider that is not there waits for one, and unparcels its result.)
            if (a != null && a.getClass().getName().equals("android.os.RemoteCallback")) {
                Hidden.call(a, "sendResult", new android.os.Bundle());
                continue;
            }
            if (a != null && RESULT_RECEIVER != null && RESULT_RECEIVER.isInstance(a)) {
                try {
                    Hidden.call(a, "send", 0, null);
                } catch (RuntimeException e) {
                    Log.w(TAG, "IResultReceiver.send failed: " + e);
                }
            }
        }
    }

    // (By suffix: the connectivity module's classes are renamed, e.g.
    // android.net.connectivity.android.net.nsd.INsdServiceConnector.)
    private static final String[] NESTED_DEFAULTS = {"android.net.nsd.INsdServiceConnector"};

    private static boolean isNestedDefault(String name) {
        for (String n : NESTED_DEFAULTS) {
            if (name.equals(n) || name.endsWith("." + n)) return true;
        }
        return false;
    }

    private static final Class<?> RESULT_RECEIVER = optionalClass("com.android.internal.os.IResultReceiver");

    private static Class<?> optionalClass(String name) {
        try {
            return Class.forName(name);
        } catch (ClassNotFoundException e) {
            return null;
        }
    }

    // Per (class, name, arity) lookups, cached: every service call goes through here, and
    // getDeclaredMethods() copies the whole method table each time.
    private static final Method NONE;
    static {
        try {
            NONE = Object.class.getDeclaredMethod("toString");
        } catch (NoSuchMethodException e) {
            throw new AssertionError(e);
        }
    }
    private static final java.util.concurrent.ConcurrentHashMap<String, Method> CACHE =
            new java.util.concurrent.ConcurrentHashMap<>();

    private static Method findVarargs(Class<?> c, String name) {
        String key = c.getName() + "#" + name + "/*";
        Method m = CACHE.get(key);
        if (m == null) {
            m = findVarargsUncached(c, name);
            CACHE.put(key, m == null ? NONE : m);
        }
        return m == NONE ? null : m;
    }

    private static Method find(Class<?> c, String name, int arity) {
        String key = c.getName() + "#" + name + "/" + arity;
        Method m = CACHE.get(key);
        if (m == null) {
            m = findUncached(c, name, arity);
            CACHE.put(key, m == null ? NONE : m);
        }
        return m == NONE ? null : m;
    }

    private static Method findVarargsUncached(Class<?> c, String name) {
        for (Method m : c.getDeclaredMethods()) {
            Class<?>[] p = m.getParameterTypes();
            if (m.getName().equals(name) && p.length == 1 && p[0] == Object[].class) {
                m.setAccessible(true);
                return m;
            }
        }
        return null;
    }

    private static Method findUncached(Class<?> c, String name, int arity) {
        for (Method m : c.getDeclaredMethods()) {
            if (m.getName().equals(name) && m.getParameterCount() == arity) {
                m.setAccessible(true);
                return m;
            }
        }
        return null;
    }
}
