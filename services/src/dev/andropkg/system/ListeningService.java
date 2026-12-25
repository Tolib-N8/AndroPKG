package dev.andropkg.system;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaRecorder;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.os.RemoteException;
import android.os.SystemClock;
import android.speech.RecognitionService;
import android.speech.RecognitionSupport;
import android.speech.RecognizerIntent;
import android.speech.SpeechRecognizer;
import android.util.Log;
import android.view.ContextThemeWrapper;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Locale;

/** SpeechRecognizer's service, and RecognizerIntent's dialog, with iOS's recognizer ({@link Speech}). */
public final class ListeningService extends RecognitionService {
    private Listening listening;

    ListeningService() {
        attachBaseContext(Speech.context());
        onCreate();
    }

    @Override
    protected void onStartListening(Intent intent, Callback to) {
        listening = new Listening(intent, new Listener() {
            @Override public void ready() throws RemoteException { to.readyForSpeech(new Bundle()); }
            @Override public void begins() throws RemoteException { to.beginningOfSpeech(); }
            @Override public void loudness(float dB) throws RemoteException { to.rmsChanged(dB); }
            @Override public void ends() throws RemoteException { to.endOfSpeech(); }
            @Override public void partial(Bundle results) throws RemoteException { to.partialResults(results); }
            @Override public void results(Bundle results) throws RemoteException { to.results(results); }
            @Override public void error(int error) throws RemoteException { to.error(error); }
        });
        listening.start();
    }

    @Override protected void onStopListening(Callback to) { if (listening != null) listening.stop(); }
    @Override protected void onCancel(Callback to) { if (listening != null) listening.cancel(); }

    @Override
    public void onCheckRecognitionSupport(Intent intent, SupportCallback to) {
        RecognitionSupport.Builder b = new RecognitionSupport.Builder();
        for (String l : Speech.languages()) b.addOnlineLanguage(l);
        to.onSupportResult(b.build());
    }

    /** RecognitionListener's calls, on the main thread; after results() or error() nothing more comes. */
    interface Listener {
        void ready() throws RemoteException;
        void begins() throws RemoteException;
        void loudness(float dB) throws RemoteException;
        void ends() throws RemoteException;
        void partial(Bundle results) throws RemoteException;
        void results(Bundle results) throws RemoteException;
        void error(int error) throws RemoteException;
    }

    /**
     * One time of listening: from the microphone (or the file that the app gives) to iOS, until the
     * speaker is silent, which iOS leaves to us to notice.
     */
    static final class Listening {
        private static final int RATE = 16000;
        private static final long NOTHING_MS = 7000, LONGEST_MS = 55000;  // (iOS hears a minute)

        private final Intent intent;
        private final Listener to;
        private final Handler main = new Handler(Looper.getMainLooper());
        private final int most;          // results
        private final boolean partial;
        private final long silenceMs;
        private long session;
        private volatile boolean over;   // no more sound
        private boolean done, began, ended;
        private String last = "";
        private volatile long lastHeard;  // when it understood something new

        private boolean allowed = HostPermissions.check(HostPermissions.MICROPHONE) == 0;

        Listening(Intent intent, Listener to) {
            this.intent = intent;
            this.to = to;
            most = Math.max(1, intent.getIntExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 5));
            partial = intent.getBooleanExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, false);
            silenceMs = Math.max(500, Math.min(10000, number(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 1500)));
        }

        @SuppressWarnings("deprecation")
        private long number(String extra, long otherwise) {  // (apps put ints, longs and strings)
            Object o = intent.getExtras() == null ? null : intent.getExtras().get(extra);
            try {
                return o == null ? otherwise : Long.parseLong(o.toString());
            } catch (NumberFormatException e) {
                return otherwise;
            }
        }

        /** The language asked for, as iOS names it; null: iOS does not have it. */
        private String language() {
            String wanted = intent.getStringExtra(RecognizerIntent.EXTRA_LANGUAGE);
            Locale l = wanted == null || wanted.isEmpty() ? Locale.getDefault() : Locale.forLanguageTag(wanted.replace('_', '-'));
            String[] all = Speech.languages();
            String tag = l.getLanguage() + "-" + l.getCountry();
            if (Arrays.asList(all).contains(tag)) return tag;
            if (l.getCountry().isEmpty()) {
                tag = l.getLanguage() + "-" + android.icu.util.ULocale.addLikelySubtags(new android.icu.util.ULocale(l.getLanguage())).getCountry();
                if (Arrays.asList(all).contains(tag)) return tag;
            }
            for (String a : all) if (Locale.forLanguageTag(a).getLanguage().equals(l.getLanguage())) return a;
            return null;
        }

        void start() {
            if (file() == null && !allowed) {
                error(SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS);
                return;
            }
            // (iOS asks the user about this separately, the first time.)
            HostPermissions.request(new String[] {HostPermissions.SPEECH}, () -> main.post(this::begin));
        }

        @SuppressWarnings("deprecation")
        private ParcelFileDescriptor file() { return intent.getParcelableExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE); }

        private void begin() {
            if (done) return;
            if (HostPermissions.check(HostPermissions.SPEECH) != 0) {
                error(SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS);
                return;
            }
            String language = language();
            if (language == null) {
                error(SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED);
                return;
            }
            ParcelFileDescriptor file = file();
            int rate = file == null ? RATE : intent.getIntExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_SAMPLING_RATE, RATE);
            ArrayList<String> hints = intent.getStringArrayListExtra(RecognizerIntent.EXTRA_BIASING_STRINGS);
            session = Speech.listen(language, rate, true, intent.getBooleanExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, false),
                    hints == null ? null : hints.toArray(new String[0]), this::heard);
            if (session == 0) {
                error(SpeechRecognizer.ERROR_SERVER_DISCONNECTED);
                return;
            }
            new Thread(() -> hear(file, rate), "listening").start();
        }

        private interface Tell { void run() throws RemoteException; }
        private void tell(Tell t) {
            try {
                t.run();
            } catch (RemoteException e) {
                Log.w("andropkg", "speech: " + e);
            }
        }
        private void later(Tell t) { main.post(() -> { if (!done) tell(t); }); }

        // The sound, on a thread of its own.
        private void hear(ParcelFileDescriptor file, int rate) {
            AudioRecord mic = null;
            InputStream in = null;
            byte[] pcm = new byte[rate / 10 * 2];  // a tenth of a second
            try {
                if (file == null) {
                    mic = new AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, rate, AudioFormat.CHANNEL_IN_MONO,
                            AudioFormat.ENCODING_PCM_16BIT, Math.max(pcm.length * 4,
                            AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)));
                    if (mic.getState() != AudioRecord.STATE_INITIALIZED) throw new IOException("no microphone");
                    mic.startRecording();
                } else {
                    in = new ParcelFileDescriptor.AutoCloseInputStream(file);
                }
                later(to::ready);
                final long start = SystemClock.elapsedRealtime();
                float quietest = 90;
                long loudAt = 0;
                while (!over) {
                    int n = mic != null ? mic.read(pcm, 0, pcm.length) : in.read(pcm, 0, pcm.length);
                    if (n <= 0) {
                        if (mic != null) throw new IOException("the microphone ended: " + n);
                        break;
                    }
                    synchronized (this) {
                        if (over) break;
                        Speech.feed(session, pcm, n);
                    }
                    float dB = loudness(pcm, n);
                    quietest = Math.min(quietest, dB);
                    later(() -> to.loudness(Math.max(-2, Math.min(10, (dB - 40) / 4))));  // (the range that Google's has)
                    if (mic == null) continue;
                    long now = SystemClock.elapsedRealtime();
                    if (dB > quietest + 12) loudAt = now;
                    long since = lastHeard;
                    boolean silent = since != 0 && now - since > silenceMs && now - loudAt > silenceMs / 2;
                    if (silent || (since == 0 && now - start > NOTHING_MS) || now - start > LONGEST_MS) break;
                }
            } catch (IOException | RuntimeException e) {
                Log.w("andropkg", "speech: " + e);
                later(() -> error(SpeechRecognizer.ERROR_AUDIO));
                return;
            } finally {
                if (mic != null) mic.release();
                if (in != null) try { in.close(); } catch (IOException ignored) {}
            }
            later(this::stop);
        }

        private static float loudness(byte[] pcm, int n) {
            double sum = 0;
            for (int i = 0; i + 1 < n; i += 2) {
                int s = (short) ((pcm[i] & 255) | pcm[i + 1] << 8);
                sum += (double) s * s;
            }
            return (float) (10 * Math.log10(sum / Math.max(1, n / 2) + 1));
        }

        private void heard(String[] texts, float[] confidences, boolean isLast, int error) {
            if (done) return;
            boolean any = texts.length > 0 && !texts[0].isEmpty();
            if (any && !texts[0].equals(last)) {
                last = texts[0];
                lastHeard = SystemClock.elapsedRealtime();
                begins();
                if (partial && !isLast) tell(() -> to.partial(bundle(texts, null)));
            }
            if (!isLast) return;
            if (!any && !last.isEmpty()) {  // (cut off: what it had understood is the result)
                finish(() -> to.results(bundle(new String[] {last}, new float[] {0})));
            } else if (any) {
                finish(() -> to.results(bundle(texts, confidences)));
            } else {
                error(error == 0 || error == SpeechRecognizer.ERROR_NO_MATCH
                        ? began ? SpeechRecognizer.ERROR_NO_MATCH : SpeechRecognizer.ERROR_SPEECH_TIMEOUT : error);
            }
        }

        private void begins() {
            if (began) return;
            began = true;
            tell(to::begins);
        }

        private Bundle bundle(String[] texts, float[] confidences) {
            Bundle b = new Bundle();
            int n = Math.min(most, texts.length);
            b.putStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION, new ArrayList<>(Arrays.asList(texts).subList(0, n)));
            if (confidences != null) b.putFloatArray(SpeechRecognizer.CONFIDENCE_SCORES, Arrays.copyOf(confidences, n));
            return b;
        }

        /** No more is said: what was is the result. */
        void stop() {
            if (done || ended || session == 0) return;
            ended = true;
            synchronized (this) {
                over = true;
            }
            if (began) tell(to::ends);
            Speech.heardAll(session);
            main.postDelayed(() -> heard(new String[0], new float[0], true, SpeechRecognizer.ERROR_NETWORK_TIMEOUT), 5000);
        }

        void cancel() { finish(() -> {}); }
        private void error(int error) { finish(() -> to.error(error)); }

        private void finish(Tell how) {
            if (done) return;
            done = true;
            synchronized (this) {
                over = true;
            }
            if (session != 0) Speech.forget(session);
            tell(how);
        }
    }

    // ---- RecognizerIntent.ACTION_RECOGNIZE_SPEECH ----

    /** The dialog over the activity that asks: what is said shows as it is understood. */
    static void ask(Activity over, Intent intent, ActivityStack.Outcome answer) {
        // (The activity that asks need not have the microphone's permission itself: iOS's is asked for.)
        HostPermissions.request(new String[] {HostPermissions.MICROPHONE}, () -> new Handler(Looper.getMainLooper()).post(() -> {
            if (over == null || over.isFinishing()) {
                answer.done(Activity.RESULT_CANCELED, null);
                return;
            }
            boolean dark = (over.getResources().getConfiguration().uiMode & android.content.res.Configuration.UI_MODE_NIGHT_MASK)
                    == android.content.res.Configuration.UI_MODE_NIGHT_YES;
            boolean russian = Locale.getDefault().getLanguage().equals("ru");
            String prompt = intent.getStringExtra(RecognizerIntent.EXTRA_PROMPT);
            Listening[] listening = new Listening[1];
            AlertDialog dialog = new AlertDialog.Builder(
                    new ContextThemeWrapper(over, dark ? android.R.style.Theme_DeviceDefault_Dialog_Alert
                            : android.R.style.Theme_DeviceDefault_Light_Dialog_Alert))
                    .setTitle(prompt != null ? prompt : russian ? "Говорите" : "Speak now")
                    .setMessage("…")
                    .setNegativeButton(android.R.string.cancel, (d, which) -> d.cancel())
                    .create();
            boolean[] answered = {false};
            Outcome once = (code, data) -> {
                if (answered[0]) return;
                answered[0] = true;
                if (dialog.isShowing()) dialog.dismiss();
                answer.done(code, data);
            };
            dialog.setCanceledOnTouchOutside(false);
            dialog.setOnCancelListener(d -> {
                if (listening[0] != null) listening[0].cancel();
                once.done(Activity.RESULT_CANCELED, null);
            });
            dialog.show();
            Intent wanted = new Intent(intent).putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true);
            listening[0] = new Listening(wanted, new Listener() {
                @Override public void ready() {}
                @Override public void begins() {}
                @Override public void loudness(float dB) {}
                @Override public void ends() {}
                @Override public void partial(Bundle b) {
                    dialog.setMessage(b.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION).get(0));
                }
                @Override public void results(Bundle b) {
                    once.done(Activity.RESULT_OK, new Intent()
                            .putStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS, b.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION))
                            .putExtra(RecognizerIntent.EXTRA_CONFIDENCE_SCORES, b.getFloatArray(SpeechRecognizer.CONFIDENCE_SCORES)));
                }
                @Override public void error(int error) {
                    Log.i("andropkg", "speech: nothing understood (" + error + ")");
                    once.done(error == SpeechRecognizer.ERROR_AUDIO || error == SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS
                                    ? RecognizerIntent.RESULT_AUDIO_ERROR
                            : error == SpeechRecognizer.ERROR_NETWORK ? RecognizerIntent.RESULT_NETWORK_ERROR
                            : error == SpeechRecognizer.ERROR_NO_MATCH || error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT
                                    ? RecognizerIntent.RESULT_NO_MATCH : RecognizerIntent.RESULT_SERVER_ERROR, null);
                }
            });
            listening[0].allowed = HostPermissions.hostAllows(HostPermissions.MICROPHONE);
            listening[0].start();
        }));
    }

    private interface Outcome { void done(int code, Intent data); }
}
