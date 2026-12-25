package dev.andropkg.test.sdk;

import android.app.Activity;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.opengl.EGL14;
import android.opengl.EGLConfig;
import android.opengl.EGLContext;
import android.opengl.EGLDisplay;
import android.opengl.EGLSurface;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Process;
import android.os.UserHandle;
import android.view.View;
import android.widget.TextView;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.lang.reflect.Array;
import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * Calls what the SDK has of getters, on every system service, on what they return, on views and on
 * classes: none may fail for want of something that Android has, or return null where the SDK says
 * that it never does. (assets/getters.txt: assets.py)
 */
public class MainActivity extends Activity {
    private static final class Getter {
        String name, descriptor;
        boolean neverNull, isStatic;
    }

    private static final class Found {
        Object object;
        String path;
        int depth;

        Found(Object object, String path, int depth) {
            this.object = object;
            this.path = path;
            this.depth = depth;
        }
    }

    /** What fails, or is null, on an Android phone as well, or stands for something this one doesn't have. */
    private static final Set<String> EXPECTED = new HashSet<>(Arrays.asList(
            // Not a service, but a flag.
            "BIND_EXTERNAL_SERVICE",
            // Nothing was made, set or stored before.
            "restrictions.getManifestRestrictions(1)", "activity.getFragmentManager.getBackStackEntryAt(1)",
            "activity.getContentResolver.getTypeInfo(1).getIcon.getUri", "android.webkit.CookieSyncManager.getInstance",
            "android.security.KeyChain.getCredentialManagementAppPolicy(1)", "android.os.Binder.getCallingUidOrThrow",
            "new android.app.ApplicationExitInfo.getProcessName", "new android.app.ApplicationStartInfo.getProcessName",
            "new android.appwidget.AppWidgetProviderInfo.getActivityInfo",
            "new android.graphics.drawable.AnimatedStateListDrawable.getStateSet(1)",
            "new android.graphics.drawable.StateListDrawable.getStateSet(1)",
            "new android.media.MediaPlayer.getDrmPropertyString(1)", "new android.media.MediaPlayer.getSelectedTrack(1)",
            "new android.media.MediaPlayer.getTrackInfo", "new android.net.StaticIpConfiguration.getIpAddress",
            "new android.print.PrintJobInfo.getAttributes", "new android.print.PrintJobInfo.getLabel",
            "new android.text.format.Time.getActualMaximum(1)",
            // An application has no display (one of the system's own has).
            "application.getDisplay",
            // Not to be made this way.
            "new android.media.AudioFormat", "new android.net.wifi.WifiNetworkSpecifier",
            "new android.app.sdksandbox.sdkprovider.SdkSandboxController",
            "new android.service.quicksettings.TileService.isLocked", "new android.service.quicksettings.TileService.isSecure",
            "new android.service.voice.VoiceInteractionService.getDisabledShowContext",
            "new android.service.voice.VoiceInteractionSession.getDisabledShowContext",
            "new android.service.voice.VoiceInteractionSession.getUserDisabledShowContext",
            // They don't have that.
            "android.icu.util.Currency.getAvailableCurrencies.getComplexity",
            "android.icu.util.Currency.getAvailableCurrencies.getDimensionality",
            "android.icu.util.Currency.getAvailableCurrencies.getPrefix",
            "android.webkit.WebView.getSafeBrowsingPrivacyPolicyUrl.getQueryParameterNames",
            "android.icu.text.DateFormat.getDateInstance.getNumberFormat.getRoundingMode",
            // No SIM card, no raw pictures, no telephone calls over RTP.
            "euicc.isSimPortAvailable(1)", "telephony_ims.getImsRcsManager(1).getUceAdapter.isUceSettingEnabled",
            "android.telephony.SmsManager.getDefault.getSubscriptionId", "android.hardware.camera2.DngCreator",
            "android.net.rtp.AudioGroup", "android.net.rtp.AudioStream", "android.net.rtp.RtpStream"));
    private final Set<String> met = new HashSet<>();

    private final Map<String, List<Getter>> getters = new HashMap<>();
    private final ArrayDeque<Found> queue = new ArrayDeque<>();
    private final Set<String> visited = new HashSet<>();
    private int called, nulls, failed, hung;
    private HandlerThread thread;

    // -Dandropkg.sdk.values=true: every answer, to read.
    private final boolean values = Boolean.getBoolean("andropkg.sdk.values");

    private static void say(String s) { System.out.println("[sdk] " + s); }

    private static String text(Object value) {
        try {
            String s = value instanceof Object[] ? java.util.Arrays.toString((Object[]) value) : String.valueOf(value);
            return (s.length() > 160 ? s.substring(0, 160) + "..." : s).replace('\n', ' ');
        } catch (Throwable e) {
            return "(toString: " + e + ")";
        }
    }

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        TextView t = new TextView(this);
        t.setText("SDK");
        setContentView(t);
        t.post(() -> new Thread(this::sweep, "sweep").start());
    }

    private void sweep() {
        String[] services;
        try (BufferedReader r = new BufferedReader(new InputStreamReader(getAssets().open("getters.txt")))) {
            services = r.readLine().split("\t");
            for (String line; (line = r.readLine()) != null; ) read(line);
        } catch (IOException e) {
            say("FAILED " + e);
            return;
        }
        for (String name : services) {
            Object service;
            try {
                service = getSystemService((String) Context.class.getField(name).get(null));
            } catch (NoSuchFieldException e) {
                continue;  // (newer than this Android)
            } catch (Throwable e) {
                report("FAILED", name, e);
                continue;
            }
            if (service == null) say("none " + name);
            else queue.add(new Found(service, name.toLowerCase(Locale.US).replace("_service", ""), 0));
        }
        queue.add(new Found(this, "activity", 0));
        queue.add(new Found(getApplication(), "application", 0));
        run();
        say("services: " + called + " called, " + nulls + " null, " + failed + " failed, " + hung + " hung");
        for (String name : new java.util.TreeSet<>(getters.keySet())) make(name);
        run();
        for (String e : EXPECTED) if (!met.contains(e)) say("no longer " + e);
        say("done: " + called + " called, " + nulls + " null, " + failed + " failed, " + hung + " hung");
        System.exit(0);
    }

    private void read(String line) {
        String[] parts = line.split("\t");
        List<Getter> list = new ArrayList<>();
        for (int i = 1; i < parts.length; i++) {
            Getter g = new Getter();
            String s = parts[i];
            if (g.neverNull = s.startsWith("!")) s = s.substring(1);
            if (g.isStatic = s.startsWith("=")) s = s.substring(1);
            int space = s.indexOf(' ');
            g.name = s.substring(0, space);
            g.descriptor = s.substring(space + 1);
            list.add(g);
        }
        getters.put(parts[0], list);
    }

    /** Objects that anyone can make: with nothing, or with a Context (views). And the static getters. */
    private void make(String name) {
        Class<?> c;
        try {
            c = Class.forName(name);
        } catch (Throwable e) {
            if (!(e instanceof ClassNotFoundException)) report("FAILED", name, e);
            return;
        }
        for (Getter g : getters.get(name)) {
            if (g.isStatic) call(c, null, g, name, 1);
        }
        if (visited.contains(name) || Modifier.isAbstract(c.getModifiers()) || c.isInterface()) return;
        for (Class<?>[] with : new Class<?>[][] {{}, {Context.class}}) {
            Constructor<?> k;
            try {
                k = c.getConstructor(with);
            } catch (NoSuchMethodException e) {
                continue;
            }
            Object[] result = new Object[1];
            Throwable e = on(() -> result[0] = k.newInstance(with.length == 0 ? new Object[0] : new Object[] {this}),
                    "new " + name);
            if (e != null) report("FAILED", "new " + name, e);
            if (result[0] != null) queue.add(new Found(result[0], "new " + name, 1));
            return;
        }
    }

    private void run() {
        for (Found f; (f = queue.poll()) != null; ) visit(f);
    }

    private void visit(Found f) {
        if (!visited.add(f.object.getClass().getName())) return;
        Set<String> done = new HashSet<>();
        for (Class<?> c = f.object.getClass(); c != null; c = c.getSuperclass()) {
            visitAs(c, f, done);
        }
    }

    private void visitAs(Class<?> c, Found f, Set<String> done) {
        for (Getter g : getters.getOrDefault(c.getName(), new ArrayList<>())) {
            if (!g.isStatic && done.add(g.name + g.descriptor)) call(c, f.object, g, f.path, f.depth);
        }
        for (Class<?> i : c.getInterfaces()) visitAs(i, f, done);
    }

    private void call(Class<?> c, Object target, Getter g, String path, int depth) {
        Method m = null;
        for (Method x : c.getDeclaredMethods()) {
            if (x.getName().equals(g.name) && descriptor(x).equals(g.descriptor)) m = x;
        }
        if (m == null || !Modifier.isPublic(m.getModifiers())) return;  // (newer than this Android)
        Class<?>[] types = m.getParameterTypes();
        Object[] args = new Object[types.length];
        for (int i = 0; i < args.length; i++) {
            args[i] = value(types[i]);
            if (args[i] == null) return;  // (nothing to give it)
        }
        String where = path + "." + g.name + (args.length == 0 ? "" : "(" + args.length + ")");
        Method method = m;
        Object[] result = new Object[1];
        method.setAccessible(true);  // (of a public interface, in a class that is not)
        Throwable e = on(() -> result[0] = method.invoke(target, args), where);
        called++;
        if (e != null) {
            boolean refused = e instanceof SecurityException;
            // What the arguments, made up as they are, or an object that has nothing yet, make of it.
            boolean usage = (args.length > 0 || path.startsWith("new ")) && (e instanceof IllegalArgumentException
                    || e instanceof IllegalStateException || e instanceof IndexOutOfBoundsException
                    || e instanceof UnsupportedOperationException || e instanceof NumberFormatException
                    || e instanceof android.util.AndroidException || e instanceof IOException
                    || e instanceof android.content.res.Resources.NotFoundException
                    || e instanceof android.content.ActivityNotFoundException);
            // An object without what it is about has nulls in it; a service must be there all the same.
            boolean empty = path.startsWith("new ") && e instanceof NullPointerException
                    && !String.valueOf(e.getMessage()).matches(".*interface method '[^']*\\.I[A-Z]\\w*\\..*");
            if (!refused && !usage && !empty) report("FAILED", where, e);
            return;
        }
        Object value = result[0];
        if (values) System.out.println("[value] " + where + ": " + text(value));
        if (value == null) {
            if (g.neverNull && !expected(where)) {
                nulls++;
                say("null " + where);
            }
            return;
        }
        if (value instanceof Collection && !((Collection<?>) value).isEmpty()) {
            value = ((Collection<?>) value).iterator().next();
        } else if (value instanceof Object[] && Array.getLength(value) > 0) {
            value = Array.get(value, 0);
        }
        if (value != null && depth < 4 && value.getClass().getName().startsWith("android.")) {
            queue.add(new Found(value, where, depth + 1));
        }
    }

    private Object value(Class<?> t) {
        if (t == int.class) return 0;
        if (t == long.class) return 0L;
        if (t == boolean.class) return false;
        if (t == float.class) return 0f;
        if (t == double.class) return 0d;
        if (t == String.class || t == CharSequence.class) return getPackageName();
        if (t == Context.class) return this;
        if (t == UserHandle.class) return Process.myUserHandle();
        if (t == ComponentName.class) return getComponentName();
        if (t == Intent.class) return new Intent(Intent.ACTION_VIEW, Uri.parse("https://example.com"));
        if (t == Uri.class) return Uri.parse("content://" + getPackageName() + "/1");
        if (t == int[].class) return new int[] {Process.myPid()};
        if (t == String[].class) return new String[] {getPackageName()};
        if (t == Locale.class) return Locale.US;
        if (t == Class.class) return View.class;
        return null;
    }

    private interface Call { void run() throws Exception; }

    /** Runs it on a thread with a Looper; one that never ends is left behind. */
    private Throwable on(Call call, String where) {
        if (thread == null) {
            thread = new HandlerThread("calls");
            thread.start();
            if (!Boolean.getBoolean("andropkg.sdk.nogl")) new Handler(thread.getLooper()).post(MainActivity::makeCurrent);
        }
        Throwable[] thrown = new Throwable[1];
        CountDownLatch ended = new CountDownLatch(1);
        new Handler(thread.getLooper()).post(() -> {
            try {
                call.run();
            } catch (InvocationTargetException e) {
                thrown[0] = e.getCause();
            } catch (Throwable e) {
                thrown[0] = e;
            }
            ended.countDown();
        });
        try {
            if (ended.await(5, TimeUnit.SECONDS)) return thrown[0];
        } catch (InterruptedException e) {
            return e;
        }
        hung++;
        say("hung " + where + " at " + frames(thread.getStackTrace()));
        thread = null;
        return null;
    }

    /** An OpenGL ES context, for GLES20 and the like. */
    private static void makeCurrent() {
        EGLDisplay d = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
        int[] version = new int[2], count = new int[1];
        EGL14.eglInitialize(d, version, 0, version, 1);
        EGLConfig[] configs = new EGLConfig[1];
        EGL14.eglChooseConfig(d, new int[] {EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT, EGL14.EGL_SURFACE_TYPE,
                EGL14.EGL_PBUFFER_BIT, EGL14.EGL_NONE}, 0, configs, 0, 1, count, 0);
        EGLContext context = EGL14.eglCreateContext(d, configs[0], EGL14.EGL_NO_CONTEXT,
                new int[] {EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE}, 0);
        EGLSurface surface = EGL14.eglCreatePbufferSurface(d, configs[0],
                new int[] {EGL14.EGL_WIDTH, 16, EGL14.EGL_HEIGHT, 16, EGL14.EGL_NONE}, 0);
        if (!EGL14.eglMakeCurrent(d, surface, surface, context)) say("FAILED eglMakeCurrent " + EGL14.eglGetError());
    }

    private boolean expected(String where) { return EXPECTED.contains(where) && (met.add(where) || true); }

    private void report(String what, String where, Throwable e) {
        if (expected(where)) return;
        failed++;
        while (e.getCause() != null && !(e instanceof NullPointerException)) e = e.getCause();
        say(what + " " + where + ": " + e + " at " + frames(e.getStackTrace()));
    }

    private static String frames(StackTraceElement[] trace) {
        StringBuilder s = new StringBuilder();
        for (int i = 0; i < Math.min(trace.length, 4); i++) {
            String c = trace[i].getClassName();
            s.append(i == 0 ? "" : " < ").append(c.substring(c.lastIndexOf('.') + 1)).append('.')
                    .append(trace[i].getMethodName());
        }
        return s.toString();
    }

    private static String descriptor(Method m) {
        StringBuilder s = new StringBuilder("(");
        for (Class<?> p : m.getParameterTypes()) s.append(descriptor(p));
        return s.append(')').append(descriptor(m.getReturnType())).toString();
    }

    private static String descriptor(Class<?> c) {
        if (c == void.class) return "V";
        if (c.isArray()) return c.getName().replace('.', '/');
        if (!c.isPrimitive()) return "L" + c.getName().replace('.', '/') + ";";
        String array = Array.newInstance(c, 0).getClass().getName();  // "[I"
        return array.substring(1);
    }
}
