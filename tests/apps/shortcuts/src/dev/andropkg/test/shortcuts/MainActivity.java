package dev.andropkg.test.shortcuts;

import android.app.Activity;
import android.content.Intent;
import android.content.pm.ShortcutInfo;
import android.content.pm.ShortcutManager;
import android.graphics.drawable.Icon;
import android.os.Bundle;
import android.os.PersistableBundle;
import android.util.Log;
import android.widget.TextView;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;

/** ShortcutManager: the manifest's shortcuts and the app's own, kept for the next launch. */
public class MainActivity extends Activity {
    private ShortcutManager sm;

    private static void log(String s) { Log.i("ShortcutsTest", "[shortcuts] " + s); }

    private interface Step { Object run() throws Exception; }
    private void step(String name, Step s) {
        try {
            log(name + ": " + s.run());
        } catch (Throwable t) {
            log(name + ": " + t.getClass().getSimpleName() + ": " + t.getMessage());
        }
    }

    private static String list(List<ShortcutInfo> all) {
        List<ShortcutInfo> sorted = new ArrayList<>(all);
        sorted.sort(Comparator.comparingInt(ShortcutInfo::getRank));
        StringBuilder s = new StringBuilder();
        for (ShortcutInfo i : sorted) {
            s.append(s.length() > 0 ? ", " : "").append(i.getId()).append('/').append(i.getShortLabel()).append('/').append(i.getRank())
                    .append(i.isDynamic() ? "d" : "").append(i.isDeclaredInManifest() ? "m" : "").append(i.isEnabled() ? "" : "-")
                    .append(i.isImmutable() ? "!" : "");
        }
        return s.toString();
    }

    private ShortcutInfo.Builder make(String id, String label, int rank) {
        PersistableBundle x = new PersistableBundle();
        x.putString("note", "n" + id);
        return new ShortcutInfo.Builder(this, id).setShortLabel(label).setRank(rank).setExtras(x)
                .setIcon(Icon.createWithBitmap(android.graphics.Bitmap.createBitmap(8, 8, android.graphics.Bitmap.Config.ARGB_8888)))
                .setIntent(new Intent(this, PageActivity.class).setAction("open." + id).putExtra("to", id).putExtra("number", 1L << 40));
    }

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        TextView t = new TextView(this);
        t.setText("Shortcuts");
        setContentView(t);
        sm = getSystemService(ShortcutManager.class);
        log("main " + getIntent().getAction());
        if (getIntent().getCategories() == null) return;
        step("before", () -> list(sm.getManifestShortcuts()) + "; " + list(sm.getDynamicShortcuts()));
        if (!sm.getDynamicShortcuts().isEmpty()) {
            step("kept", () -> {
                ShortcutInfo s = sm.getDynamicShortcuts().get(0);
                return s.getExtras().getString("note") + " " + s.getActivity().getShortClassName() + " " + s.getIntent();
            });
            return;
        }
        step("set", () -> sm.setDynamicShortcuts(Arrays.asList(make("b", "Beta", 5).build(), make("a", "Alpha", 1).build())) + " " + list(sm.getDynamicShortcuts()));
        step("add", () -> sm.addDynamicShortcuts(Collections.singletonList(make("c", "Gamma", 0).build())) + " " + list(sm.getDynamicShortcuts()));
        step("update", () -> sm.updateShortcuts(Collections.singletonList(new ShortcutInfo.Builder(this, "a").setShortLabel("Alef").build()))
                + " " + list(sm.getDynamicShortcuts()));
        step("push", () -> {
            for (int i = 0; i < 14; i++) sm.pushDynamicShortcut(make("p" + i, "P" + i, 0).build());
            return sm.getDynamicShortcuts().size() + " " + list(sm.getDynamicShortcuts()).startsWith("p13/P13/0d, p12/");
        });
        step("too many", () -> sm.addDynamicShortcuts(Collections.singletonList(make("x", "X", 0).build())));
        step("manifest's", () -> { sm.removeDynamicShortcuts(Collections.singletonList("compose")); return "removed"; });
        step("no label", () -> sm.addDynamicShortcuts(Collections.singletonList(new ShortcutInfo.Builder(this, "z").setIntent(new Intent("z")).build())));
        step("remove", () -> {
            sm.removeAllDynamicShortcuts();
            sm.setDynamicShortcuts(Arrays.asList(make("one", "One", 0).build(), make("two", "Two", 1).build()));
            sm.disableShortcuts(Collections.singletonList("one"));
            return list(sm.getDynamicShortcuts());
        });
        step("pin", () -> sm.isRequestPinShortcutSupported() + " " + sm.requestPinShortcut(make("q", "Q", 0).build(), null) + " "
                + (sm.createShortcutResultIntent(make("q", "Q", 0).build()) != null) + " " + sm.getPinnedShortcuts().size());
        step("limits", () -> sm.getMaxShortcutCountPerActivity() + " " + sm.isRateLimitingActive() + " " + (sm.getIconMaxWidth() >= 96));
        sm.reportShortcutUsed("two");
        log("done");
    }
}
