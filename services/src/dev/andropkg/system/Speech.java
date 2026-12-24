package dev.andropkg.system;

import android.app.Service;
import android.content.ComponentName;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.ResolveInfo;
import android.content.pm.ServiceInfo;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.speech.RecognitionService;
import android.speech.tts.TextToSpeech;
import android.util.Log;
import java.util.HashMap;
import java.util.Map;
import java.util.function.Consumer;

/**
 * The phone's speech: a package with a speech engine ({@link SpeechService}: iOS's voices) and a
 * recognizer ({@link ListeningService}: iOS's), as Google's app has them on Android. Apps find and
 * bind them like any other package's services (TextToSpeech, SpeechRecognizer). Natives: speech.mm.
 */
final class Speech {
    static final String PACKAGE = "dev.andropkg.speech";
    static final ComponentName VOICE = new ComponentName(PACKAGE, SpeechService.class.getName());
    static final ComponentName EARS = new ComponentName(PACKAGE, ListeningService.class.getName());

    private Speech() {}

    // ---- the package ----

    static ApplicationInfo applicationInfo() {
        ApplicationInfo info = new ApplicationInfo();
        info.packageName = info.processName = PACKAGE;
        info.nonLocalizedLabel = "iOS";
        info.flags = ApplicationInfo.FLAG_SYSTEM | ApplicationInfo.FLAG_INSTALLED;
        info.enabled = true;
        info.targetSdkVersion = 34;
        return info;
    }

    static PackageInfo packageInfo() {
        PackageInfo info = new PackageInfo();
        info.packageName = PACKAGE;
        info.versionName = "14";
        info.setLongVersionCode(34);
        info.applicationInfo = applicationInfo();
        return info;
    }

    private static ServiceInfo serviceInfo(ComponentName name) {
        ServiceInfo info = new ServiceInfo();
        info.packageName = PACKAGE;
        info.name = name.getClassName();
        info.processName = PACKAGE;
        info.applicationInfo = applicationInfo();
        info.nonLocalizedLabel = info.applicationInfo.nonLocalizedLabel;
        info.exported = info.enabled = true;
        return info;
    }

    /** Its service for the intent, or null. */
    static ServiceInfo service(Intent intent) {
        ComponentName c = intent.getComponent();
        if (c != null) return c.equals(VOICE) || c.equals(EARS) ? serviceInfo(c) : null;
        if (intent.getPackage() != null && !PACKAGE.equals(intent.getPackage())) return null;
        if (TextToSpeech.Engine.INTENT_ACTION_TTS_SERVICE.equals(intent.getAction())) return serviceInfo(VOICE);
        if (RecognitionService.SERVICE_INTERFACE.equals(intent.getAction())) return serviceInfo(EARS);
        return null;
    }

    static ResolveInfo resolve(Intent intent) {
        ServiceInfo info = service(intent);
        if (info == null) return null;
        ResolveInfo r = new ResolveInfo();
        r.serviceInfo = info;
        r.isDefault = true;
        return r;
    }

    /** Whether the intent is for one of its activities. */
    static boolean takes(Intent intent) {
        String a = intent.getAction();
        return TextToSpeech.Engine.ACTION_CHECK_TTS_DATA.equals(a) || android.speech.RecognizerIntent.ACTION_RECOGNIZE_SPEECH.equals(a);
    }

    /** RecognizerIntent's dialog; the old question whether the engine has its voices. */
    static boolean start(Intent intent, IBinder resultTo, String resultWho, int requestCode, ActivityStack stack) {
        if (!takes(intent) || (namedPackage(intent) != null && !PACKAGE.equals(namedPackage(intent)))) return false;
        if (TextToSpeech.Engine.ACTION_CHECK_TTS_DATA.equals(intent.getAction())) {
            stack.startFlow(resultTo, resultWho, requestCode,
                    answer -> answer.done(TextToSpeech.Engine.CHECK_VOICE_DATA_PASS, SpeechService.languages()));
            return true;
        }
        Object thread = Hidden.callStatic(Hidden.cls("android.app.ActivityThread"), "currentActivityThread");
        android.app.Activity over = resultTo == null ? null : (android.app.Activity) Hidden.call(thread, "getActivity", resultTo);
        stack.startFlow(resultTo, resultWho, requestCode, answer -> ListeningService.ask(over, intent, answer));
        return true;
    }

    private static String namedPackage(Intent intent) {
        return intent.getComponent() != null ? intent.getComponent().getPackageName() : intent.getPackage();
    }

    // ---- its services, which live in this process, once made for good ----

    /** What a service needs to be one: the app's context, under the package's name. */
    static Context context() {
        return new ContextWrapper(SystemIntents.app()) {
            private final ApplicationInfo info = Speech.applicationInfo();
            @Override public ApplicationInfo getApplicationInfo() { return info; }
            @Override public String getPackageName() { return PACKAGE; }
            @Override public Context getApplicationContext() { return this; }
        };
    }

    private static final Map<ComponentName, IBinder> binders = new HashMap<>();
    private static Handler worker;

    /** Calls `bound` with the service's binder, on another thread. */
    static void bind(ServiceInfo info, Consumer<IBinder> bound) {
        ComponentName name = new ComponentName(info.packageName, info.name);
        synchronized (binders) {
            if (worker == null) {
                android.os.HandlerThread t = new android.os.HandlerThread("speech");
                t.start();
                worker = new Handler(t.getLooper());  // (iOS takes a moment to list its voices)
            }
        }
        worker.post(() -> {
            IBinder b = binders.get(name);
            if (b == null) {
                try {
                    boolean voice = name.equals(VOICE);
                    Service s = voice ? new SpeechService() : new ListeningService();
                    b = s.onBind(new Intent(voice ? TextToSpeech.Engine.INTENT_ACTION_TTS_SERVICE
                            : RecognitionService.SERVICE_INTERFACE));
                    binders.put(name, b);
                } catch (Throwable t) {
                    Log.e("andropkg", "speech: " + name.getClassName(), t);
                    return;
                }
            }
            bound.accept(b);
        });
    }

    /** IRecognitionServiceManager ("speech_recognition"): how a SpeechRecognizer gets its service. */
    static final class Recognizers {
        public void createSession(ComponentName name, IBinder client, boolean onDevice, Object callback) {
            Intent intent = new Intent(RecognitionService.SERVICE_INTERFACE);
            if (name != null) intent.setComponent(name);
            ServiceInfo info = service(intent);
            if (info == null) {
                Hidden.call(callback, "onError", 5 /* ERROR_CLIENT */);
                return;
            }
            bind(info, b -> Hidden.call(callback, "onSuccess",
                    Hidden.callStatic(Hidden.cls("android.speech.IRecognitionService$Stub"), "asInterface", b)));
        }
    }

    /** ITextToSpeechManager ("texttospeech"): how a TextToSpeech gets its engine. */
    static final class Voices {
        public void createSession(String engine, Object callback) {
            if (!PACKAGE.equals(engine)) {
                Hidden.call(callback, "onError", "no engine " + engine);
                return;
            }
            Object session = LocalService.create("android.speech.tts.ITextToSpeechSession", new Object() {
                public void disconnect() { Hidden.call(callback, "onDisconnected"); }
            }).iface;
            bind(serviceInfo(VOICE), b -> Hidden.call(callback, "onConnected", session, b));
        }
    }

    // ---- iOS's voices ----

    /** Each "identifier\tname\tlanguage\tquality (1 to 3)". */
    static native String[] voices();
    static native String defaultVoice(String language);
    /** Begins to say it, into memory; speed 1 and pitch 1 are normal. All but stop() are for one thread. */
    static native long say(String text, String voice, float speed, float pitch);
    /** Samples a second (mono, 16 bits), once there is something to hear; 0: there is nothing. Waits. */
    static native int rate(long saying);
    /** Bytes read; 0 at the end. Waits. */
    static native int read(long saying, byte[] pcm);
    /** {frame, start, end}: where the next word of the text begins in what was read; or null. */
    static native int[] word(long saying);
    static native void stop(long saying);
    static native void close(long saying);

    // ---- iOS's recognizer ----

    interface Heard {
        /** What it understood so far, the likeliest first; `error`: SpeechRecognizer.ERROR_*, or 0. */
        void onHeard(String[] texts, float[] confidences, boolean last, int error);
    }

    private static final Map<Long, Heard> sessions = new HashMap<>();

    static native String[] languages();
    private static native long listen(String language, int rate, boolean partial, boolean offline, String[] hints);
    static native void feed(long session, byte[] pcm, int bytes);
    static native void heardAll(long session);
    private static native void deaf(long session);

    /** 0: iOS does not know the language, or cannot listen now. Tells on the main thread. */
    static long listen(String language, int rate, boolean partial, boolean offline, String[] hints, Heard heard) {
        synchronized (sessions) {
            long s = listen(language, rate, partial, offline, hints);
            if (s != 0) sessions.put(s, heard);
            return s;
        }
    }

    static void forget(long session) {
        synchronized (sessions) {
            if (sessions.remove(session) == null) return;
        }
        deaf(session);
    }

    // Called by speech.mm, on any thread.
    private static void onHeard(long session, String[] texts, float[] confidences, boolean last, int error) {
        new Handler(Looper.getMainLooper()).post(() -> {
            Heard h;
            synchronized (sessions) {
                h = sessions.get(session);
            }
            if (h != null) h.onHeard(texts, confidences, last, error);
        });
    }
}
