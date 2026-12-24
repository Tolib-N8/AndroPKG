package dev.andropkg.system;

import android.media.AudioFormat;
import android.speech.tts.SynthesisCallback;
import android.speech.tts.SynthesisRequest;
import android.speech.tts.TextToSpeech;
import android.speech.tts.TextToSpeechService;
import android.speech.tts.Voice;
import android.util.Log;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.MissingResourceException;

/** TextToSpeech's engine with iOS's voices ({@link Speech}); Android's own class queues and plays. */
public final class SpeechService extends TextToSpeechService {
    private static final class IosVoice {
        final String id;
        final Locale locale;
        final String language, country;  // ISO 639-2 and 3166-3, as this API has them ("eng", "USA")
        final int quality;

        IosVoice(String line) {
            String[] f = line.split("\t");
            id = f[0];
            locale = Locale.forLanguageTag(f[2]);
            language = iso3(locale, true);
            country = iso3(locale, false);
            quality = f[3].equals("3") ? Voice.QUALITY_VERY_HIGH : f[3].equals("2") ? Voice.QUALITY_HIGH : Voice.QUALITY_NORMAL;
        }
    }

    private final List<IosVoice> voices = new ArrayList<>();
    private volatile IosVoice current;
    private volatile long saying;  // (closed under the lock)
    private final Object lock = new Object();

    SpeechService() {
        for (String line : Speech.voices()) {
            IosVoice v = new IosVoice(line);
            if (!v.language.isEmpty()) voices.add(v);
        }
        Log.i("andropkg", "speech: " + voices.size() + " voices");
        attachBaseContext(Speech.context());
        onCreate();
    }

    /** What ACTION_CHECK_TTS_DATA answers. */
    static android.content.Intent languages() {
        java.util.TreeSet<String> all = new java.util.TreeSet<>();
        for (String line : Speech.voices()) {
            IosVoice v = new IosVoice(line);
            if (!v.language.isEmpty()) all.add(v.country.isEmpty() ? v.language : v.language + "-" + v.country);
        }
        return new android.content.Intent()
                .putStringArrayListExtra(TextToSpeech.Engine.EXTRA_AVAILABLE_VOICES, new ArrayList<>(all))
                .putStringArrayListExtra(TextToSpeech.Engine.EXTRA_UNAVAILABLE_VOICES, new ArrayList<>());
    }

    private static String iso3(Locale l, boolean language) {
        try {
            return language ? l.getISO3Language() : l.getISO3Country();
        } catch (MissingResourceException e) {
            return language ? "" : l.getCountry();  // ("001", the world)
        }
    }

    private static boolean same(String a, String b) { return a != null && a.equalsIgnoreCase(b); }

    /** iOS's own choice for the language and country; for a language alone, that of its main country. */
    private IosVoice find(String language, String country) {
        if (language == null || language.isEmpty()) return null;
        // (Callers may use the short codes, too.)
        String lang = iso3(new Locale(language), true), land = country == null ? "" : iso3(new Locale("", country), false);
        IosVoice first = null;
        for (IosVoice v : voices) {
            if (!same(v.language, lang) || (!land.isEmpty() && !same(v.country, land))) continue;
            if (first == null) first = v;
        }
        if (first == null) return null;
        Locale of = first.locale;
        if (land.isEmpty()) {
            Locale phone = Locale.getDefault();
            of = same(iso3(phone, true), lang) ? phone
                    : android.icu.util.ULocale.addLikelySubtags(new android.icu.util.ULocale(first.locale.getLanguage())).toLocale();
        }
        IosVoice best = byId(Speech.defaultVoice(of.getLanguage() + "-" + of.getCountry()));
        return best != null && same(best.language, lang) && (land.isEmpty() || same(best.country, land)) ? best : first;
    }

    private IosVoice byId(String id) {
        for (IosVoice v : voices) if (v.id.equals(id)) return v;
        return null;
    }

    @Override
    protected int onIsLanguageAvailable(String lang, String country, String variant) {
        if (country != null && !country.isEmpty() && find(lang, country) != null) return TextToSpeech.LANG_COUNTRY_AVAILABLE;
        return find(lang, "") != null ? TextToSpeech.LANG_AVAILABLE : TextToSpeech.LANG_NOT_SUPPORTED;
    }

    @Override
    protected int onLoadLanguage(String lang, String country, String variant) {
        int available = onIsLanguageAvailable(lang, country, variant);
        if (available >= 0) current = find(lang, available == TextToSpeech.LANG_AVAILABLE ? "" : country);
        return available;
    }

    @Override
    protected String[] onGetLanguage() {
        IosVoice v = current;
        return v == null ? new String[] {"", "", ""} : new String[] {v.language, v.country, ""};
    }

    @Override
    public List<Voice> onGetVoices() {
        List<Voice> all = new ArrayList<>();
        for (IosVoice v : voices) {
            all.add(new Voice(v.id, v.locale, v.quality, Voice.LATENCY_NORMAL, false, new HashSet<>()));
        }
        return all;
    }

    @Override
    public String onGetDefaultVoiceNameFor(String lang, String country, String variant) {
        IosVoice v = find(lang, country);
        if (v == null) v = find(lang, "");
        return v == null ? null : v.id;
    }

    @Override
    public int onIsValidVoiceName(String name) { return byId(name) != null ? TextToSpeech.SUCCESS : TextToSpeech.ERROR; }

    @Override
    public int onLoadVoice(String name) {
        IosVoice v = byId(name);
        if (v == null) return TextToSpeech.ERROR;
        current = v;
        return TextToSpeech.SUCCESS;
    }

    @Override
    protected void onStop() {
        synchronized (lock) {
            if (saying != 0) Speech.stop(saying);
        }
    }

    @Override
    protected void onSynthesizeText(SynthesisRequest request, SynthesisCallback callback) {
        IosVoice v = byId(request.getVoiceName());
        if (v == null) v = find(request.getLanguage(), request.getCountry());
        if (v == null) v = find(request.getLanguage(), "");
        if (v == null) v = current;
        long s = Speech.say(request.getCharSequenceText().toString(), v == null ? null : v.id,
                request.getSpeechRate() / 100f, request.getPitch() / 100f);
        saying = s;
        try {
            int rate = Speech.rate(s);
            // (Nothing to hear, as of an empty text, is said, too.)
            if (callback.start(rate > 0 ? rate : 22050, AudioFormat.ENCODING_PCM_16BIT, 1) != TextToSpeech.SUCCESS) return;
            byte[] pcm = new byte[Math.min(callback.getMaxBufferSize(), 4096) & ~1];
            for (int n; rate > 0 && (n = Speech.read(s, pcm)) > 0; ) {
                for (int[] w; (w = Speech.word(s)) != null; ) callback.rangeStart(w[0], w[1], w[2]);
                if (callback.audioAvailable(pcm, 0, n) != TextToSpeech.SUCCESS) return;  // (stopped)
            }
            callback.done();
        } finally {
            synchronized (lock) {
                saying = 0;
                Speech.close(s);
            }
        }
    }
}
