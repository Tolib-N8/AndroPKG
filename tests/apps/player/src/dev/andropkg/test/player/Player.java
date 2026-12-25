package dev.andropkg.test.player;

import android.media.MediaPlayer;
import android.os.SystemClock;
import java.util.ArrayList;
import java.util.List;

/** A MediaPlayer whose events are written down, and can be waited for. */
class Player extends MediaPlayer {
    private static class Event {
        final String text;
        final long at = SystemClock.uptimeMillis();

        Event(String text) { this.text = text; }
    }

    private final List<Event> events = new ArrayList<>();
    private int seen;  // those before it have been waited for
    volatile boolean handles = true;  // errors

    Player() {
        setOnPreparedListener(p -> add("prepared"));
        setOnCompletionListener(p -> add("complete"));
        setOnSeekCompleteListener(p -> add("sought"));
        setOnVideoSizeChangedListener((p, w, h) -> add("size " + w + "x" + h));
        setOnInfoListener((p, what, extra) -> {
            add("info " + what);
            return true;
        });
        setOnErrorListener((p, what, extra) -> {
            add("error " + what + " " + extra);
            return handles;
        });
        setOnTimedTextListener((p, text) -> add("text " + (text == null ? null : text.getText().trim().replace("\r", "").replace('\n', '/'))));
    }

    private synchronized void add(String text) {
        events.add(new Event(text));
        notifyAll();
    }

    /** When the next event that begins so came (uptimeMillis). */
    synchronized long await(String text) throws InterruptedException {
        final long end = SystemClock.uptimeMillis() + 15000;
        while (true) {
            for (; seen < events.size(); seen++) if (events.get(seen).text.startsWith(text)) return events.get(seen++).at;
            final long left = end - SystemClock.uptimeMillis();
            if (left <= 0) throw new IllegalStateException("no \"" + text + "\" but " + events());
            wait(left);
        }
    }

    /** All that have come. */
    synchronized List<String> events() {
        List<String> all = new ArrayList<>();
        for (Event e : events) all.add(e.text);
        return all;
    }

    synchronized boolean had(String text) { return events().contains(text); }
}
