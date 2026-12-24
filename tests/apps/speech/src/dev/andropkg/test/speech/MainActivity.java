package dev.andropkg.test.speech;

import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.speech.RecognitionListener;
import android.speech.RecognizerIntent;
import android.speech.SpeechRecognizer;
import android.speech.tts.TextToSpeech;
import android.speech.tts.UtteranceProgressListener;
import android.speech.tts.Voice;
import android.util.Log;
import android.widget.TextView;
import java.io.File;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

/** TextToSpeech with iOS's voices (silent: volume 0, and files), and SpeechRecognizer with a pretend one. */
public class MainActivity extends Activity {
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final LinkedBlockingQueue<String> said = new LinkedBlockingQueue<>();
    private final LinkedBlockingQueue<String> results = new LinkedBlockingQueue<>();
    private TextToSpeech tts;

    private static void log(String s) { Log.i("SpeechTest", "[speech] " + s); }

    private interface Step { String run() throws Exception; }
    private void step(String name, Step s) {
        try {
            log(name + ": " + s.run());
        } catch (Throwable t) {
            Log.e("SpeechTest", "[speech] " + name + ": " + t, t);
        }
    }

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        TextView t = new TextView(this);
        t.setText("Speech");
        setContentView(t);
        ui.postDelayed(() -> new Thread(this::steps, "steps").start(), 300);
    }

    private static String names(List<ResolveInfo> list) {
        StringBuilder s = new StringBuilder();
        for (ResolveInfo r : list) {
            String n = r.serviceInfo != null ? r.serviceInfo.name : r.activityInfo.name;
            s.append(s.length() > 0 ? "," : "").append(n.substring(n.lastIndexOf('.') + 1)).append(r.priority);
        }
        return s.toString();
    }

    private void steps() {
        PackageManager pm = getPackageManager();
        step("queries", () -> {
            Intent event = new Intent("dev.andropkg.test.EVENT");
            ResolveInfo one = pm.resolveService(event, 0);
            return names(pm.queryIntentServices(event, PackageManager.GET_META_DATA)) + " best=" + names(java.util.Collections.singletonList(one))
                    + " meta=" + pm.queryIntentServices(event, PackageManager.GET_META_DATA).get(1).serviceInfo.metaData.getString("part")
                    + " receivers=" + names(pm.queryBroadcastReceivers(new Intent("dev.andropkg.test.HEARD").setPackage(getPackageName()), 0))
                    + " by name=" + names(pm.queryIntentServices(new Intent(this, Parts.Low.class), 0))
                    + " none=" + pm.queryIntentServices(new Intent("dev.andropkg.test.NOTHING"), 0).size()
                    + " elsewhere=" + pm.queryIntentServices(new Intent("dev.andropkg.test.EVENT").setPackage("com.other"), 0).size();
        });
        step("engine", () -> {
            CountDownLatch ready = new CountDownLatch(1);
            int[] status = {-9};
            ui.post(() -> tts = new TextToSpeech(this, s -> { status[0] = s; ready.countDown(); }));
            ready.await(10, TimeUnit.SECONDS);
            List<TextToSpeech.EngineInfo> engines = tts.getEngines();
            tts.setOnUtteranceProgressListener(new UtteranceProgressListener() {
                @Override public void onStart(String id) { said.add("start " + id); }
                @Override public void onDone(String id) { said.add("done " + id); }
                @Override public void onError(String id) { said.add("error " + id); }
                @Override public void onStop(String id, boolean interrupted) { said.add("stop " + id + " " + interrupted); }
                @Override public void onRangeStart(String id, int start, int end, int frame) { said.add("range " + start + "-" + end); }
            });
            return "status=" + status[0] + " engines=" + engines.size() + " default=" + tts.getDefaultEngine().equals(engines.get(0).name)
                    + " voices>5=" + (tts.getVoices().size() > 5) + " voice=" + (tts.getVoice() != null);
        });
        step("languages", () -> {
            StringBuilder s = new StringBuilder();
            for (Locale l : new Locale[] {Locale.US, new Locale("ru", "RU"), new Locale("ru"), new Locale("en", "KZ"), new Locale("tlh")}) {
                s.append(tts.isLanguageAvailable(l)).append(',');
            }
            s.append(" set=").append(tts.setLanguage(new Locale("ru"))).append(' ').append(tts.getVoice().getLocale());
            s.append(" set=").append(tts.setLanguage(Locale.UK)).append(' ').append(tts.getVoice().getLocale());
            for (Voice v : tts.getVoices()) {
                if (v.getLocale().equals(Locale.US)) { s.append(" voice=").append(tts.setVoice(v)).append(' ').append(tts.getVoice().equals(v)); break; }
            }
            s.append(" english=").append(tts.setLanguage(Locale.US));
            return s.toString();
        });
        Bundle quiet = new Bundle();
        quiet.putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, 0f);
        step("speak", () -> {
            tts.speak("Hello big world", TextToSpeech.QUEUE_FLUSH, quiet, "a");
            tts.playSilentUtterance(200, TextToSpeech.QUEUE_ADD, "b");
            String began = until("range 0-5");
            boolean speaking = tts.isSpeaking();
            return began + ", " + until("done b") + " speaking=" + speaking;
        });
        step("stop", () -> {
            tts.speak("one two three four five six seven eight nine ten eleven twelve thirteen fourteen fifteen sixteen", TextToSpeech.QUEUE_FLUSH, quiet, "long");
            String s = until("range 4-7");
            Thread.sleep(100);
            tts.stop();
            String after = until("stop long true");
            return "began=" + s.startsWith("start long") + " stopped=" + after.endsWith("stop long true") + " speaking=" + tts.isSpeaking();
        });
        step("file", () -> {
            long normal = wave(1), fast = wave(2);
            return "seconds=" + (normal > 1500 && normal < 6000) + " twice as fast=" + (normal > fast * 1.6 && normal < fast * 2.6);
        });
        step("old check", () -> {
            ui.post(() -> startActivityForResult(new Intent(TextToSpeech.Engine.ACTION_CHECK_TTS_DATA), 1));
            return results.poll(5, TimeUnit.SECONDS);
        });
        step("shutdown", () -> { tts.shutdown(); return "ok"; });

        Intent listen = new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                .putExtra(RecognizerIntent.EXTRA_LANGUAGE, "en-US");
        step("recognizer", () -> "available=" + SpeechRecognizer.isRecognitionAvailable(this) + " dialog="
                + pm.queryIntentActivities(listen, 0).size() + " heard: " + recognize(new Intent(listen).putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true), false));
        step("one result", () -> recognize(new Intent(listen).putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1), false));
        step("no such language", () -> recognize(new Intent(listen).putExtra(RecognizerIntent.EXTRA_LANGUAGE, "tlh"), false));
        step("cancelled", () -> recognize(listen, true));
        step("from a file", () -> {
            ParcelFileDescriptor[] pipe = ParcelFileDescriptor.createPipe();
            new Thread(() -> {
                try (OutputStream out = new ParcelFileDescriptor.AutoCloseOutputStream(pipe[1])) {
                    for (int i = 0; i < 40; i++) out.write(new byte[3200]);
                } catch (java.io.IOException e) {
                    log("pipe: " + e);
                }
            }).start();
            return recognize(new Intent(listen).putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE, pipe[0]), false);
        });
        step("dialog", () -> {
            ui.post(() -> startActivityForResult(new Intent(listen).putExtra(RecognizerIntent.EXTRA_PROMPT, "Say it"), 2));
            return results.poll(15, TimeUnit.SECONDS);
        });
        log("done");
    }

    /** All that was told until `last` was. */
    private String until(String last) throws InterruptedException {
        StringBuilder s = new StringBuilder();
        for (String e; (e = said.poll(8, TimeUnit.SECONDS)) != null; ) {
            s.append(s.length() > 0 ? ", " : "").append(e);
            if (e.equals(last)) return s.toString();
        }
        return s + " (no " + last + ")";
    }

    /** How long it takes to say it, in ms, as a file. */
    private long wave(float speed) throws Exception {
        tts.setSpeechRate(speed);
        File f = new File(getCacheDir(), "speech.wav");
        tts.synthesizeToFile("The quick brown fox jumps over the lazy dog", new Bundle(), f, "file");
        until("done file");
        ByteBuffer b = ByteBuffer.wrap(Files.readAllBytes(f.toPath())).order(ByteOrder.LITTLE_ENDIAN);
        int rate = b.getInt(24), bytes = b.getInt(40), loud = 0;
        for (int i = 44; i + 1 < b.limit(); i += 2) loud = Math.max(loud, Math.abs(b.getShort(i)));
        return loud > 2000 ? bytes * 1000L / 2 / rate : -1;
    }

    private String recognize(Intent intent, boolean cancel) throws InterruptedException {
        LinkedBlockingQueue<String> told = new LinkedBlockingQueue<>();
        SpeechRecognizer[] r = new SpeechRecognizer[1];
        ui.post(() -> {
            r[0] = SpeechRecognizer.createSpeechRecognizer(this);
            r[0].setRecognitionListener(new RecognitionListener() {
                private boolean loud;
                private String of(Bundle b) { return String.valueOf(b.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)); }
                @Override public void onReadyForSpeech(Bundle b) { told.add("ready"); }
                @Override public void onBeginningOfSpeech() { told.add("begins"); }
                @Override public void onRmsChanged(float dB) { if (!loud) told.add("sound"); loud = true; }
                @Override public void onBufferReceived(byte[] b) {}
                @Override public void onEndOfSpeech() { told.add("ends"); }
                @Override public void onError(int e) { told.add("error " + e); told.add("."); }
                @Override public void onPartialResults(Bundle b) { told.add(of(b)); }
                @Override public void onResults(Bundle b) { told.add("results " + of(b) + " " + b.getFloatArray(SpeechRecognizer.CONFIDENCE_SCORES).length); told.add("."); }
                @Override public void onEvent(int type, Bundle b) {}
            });
            r[0].startListening(intent);
        });
        if (cancel) {
            Thread.sleep(800);
            ui.post(r[0]::cancel);
        }
        StringBuilder s = new StringBuilder();
        for (String e; (e = told.poll(cancel ? 2 : 12, TimeUnit.SECONDS)) != null && !e.equals("."); ) s.append(s.length() > 0 ? ", " : "").append(e);
        ui.post(r[0]::destroy);
        return s.toString();
    }

    @Override
    protected void onActivityResult(int request, int result, Intent data) {
        if (request == 1) {
            ArrayList<String> v = data.getStringArrayListExtra(TextToSpeech.Engine.EXTRA_AVAILABLE_VOICES);
            results.add("result=" + result + " eng-USA=" + v.contains("eng-USA"));
        } else {
            results.add("result=" + result + " " + (data == null ? null : data.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)));
        }
    }
}
