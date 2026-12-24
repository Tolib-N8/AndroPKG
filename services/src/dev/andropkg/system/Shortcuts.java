package dev.andropkg.system;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.IntentSender;
import android.content.pm.ActivityInfo;
import android.content.pm.ShortcutInfo;
import android.content.res.Resources;
import android.content.res.XmlResourceParser;
import android.net.Uri;
import android.os.Parcel;
import android.util.Log;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * IShortcutService (ShortcutService): the app's shortcuts, those of its manifest and those it makes.
 * The first four are quick actions of the icon on iOS's home screen (host-app, main.mm); the one
 * the user chooses comes back as a link, andropkg-shortcut:id (HostApp). There is no pinning:
 * iOS lets no app put icons on the home screen.
 */
final class Shortcuts {
    static final Shortcuts INSTANCE = new Shortcuts();
    static final String LINK = "andropkg-shortcut";
    private static final String TAG = "andropkg-shortcuts";
    // ShortcutInfo's
    private static final int DYNAMIC = 1, MANIFEST = 1 << 5, DISABLED = 1 << 6, STRINGS_RESOLVED = 1 << 7, IMMUTABLE = 1 << 8,
            RETURNED_BY_SERVICE = 1 << 10, CACHED = 1 << 14;
    private static final int REMOVE_ICON = 1, REMOVE_FOR_CREATOR = REMOVE_ICON | 1 << 3;
    // ShortcutManager's
    private static final int MATCH_MANIFEST = 1, MATCH_DYNAMIC = 2, MATCH_CACHED = 8;
    private static final int MAX = 15, FILE_VERSION = 1;

    private Map<String, ShortcutInfo> all;
    private String told;

    private Shortcuts() {}

    private static Context app() { return SystemIntents.app(); }
    private static File store() { return new File(AndroPkgSystem.dataDir, "andropkg_shortcuts"); }

    private static boolean has(ShortcutInfo s, int flag) { return (Boolean) Hidden.call(s, "hasFlags", flag); }

    // ---- what there is ----

    private Map<String, ShortcutInfo> all() {
        if (all != null) return all;
        all = new LinkedHashMap<>();
        for (ShortcutInfo s : ofManifest()) all.put(s.getId(), s);
        for (ShortcutInfo s : load()) if (!all.containsKey(s.getId())) all.put(s.getId(), s);
        return all;
    }

    /** The launcher activities' android.app.shortcuts. */
    private static List<ShortcutInfo> ofManifest() {
        List<ShortcutInfo> out = new ArrayList<>();
        Resources res = app().getResources();
        String ns = "http://schemas.android.com/apk/res/android";
        for (ActivityInfo a : AndroPkgSystem.activityInfos()) {
            int xml = a.metaData == null ? 0 : a.metaData.getInt("android.app.shortcuts", 0);
            if (xml == 0) continue;
            try (XmlResourceParser p = res.getXml(xml)) {
                ShortcutInfo.Builder b = null;
                String id = null;
                boolean enabled = false;
                List<Intent> intents = new ArrayList<>();
                Set<String> categories = new HashSet<>();
                int rank = 0;
                for (int ev; (ev = p.next()) != XmlResourceParser.END_DOCUMENT; ) {
                    if (ev == XmlResourceParser.END_TAG && "shortcut".equals(p.getName()) && b != null) {
                        if (!intents.isEmpty() || !enabled) {
                            if (intents.isEmpty()) intents.add(new Intent(Intent.ACTION_VIEW));
                            if (!categories.isEmpty()) b.setCategories(categories);
                            ShortcutInfo s = b.setIntents(intents.toArray(new Intent[0])).setRank(rank++).build();
                            Hidden.call(s, "addFlags", MANIFEST | IMMUTABLE | STRINGS_RESOLVED | (enabled ? 0 : DISABLED));
                            out.add(s);
                        }
                        b = null;
                    }
                    if (ev != XmlResourceParser.START_TAG) continue;
                    if ("shortcut".equals(p.getName())) {
                        id = text(res, p, ns, "shortcutId");
                        String label = text(res, p, ns, "shortcutShortLabel"), longer = text(res, p, ns, "shortcutLongLabel");
                        if (id == null || label == null) continue;
                        enabled = p.getAttributeBooleanValue(ns, "enabled", true);
                        b = new ShortcutInfo.Builder(app(), id).setShortLabel(label).setActivity(new ComponentName(a.packageName, a.name));
                        if (longer != null) b.setLongLabel(longer);
                        String off = text(res, p, ns, "shortcutDisabledMessage");
                        if (off != null) b.setDisabledMessage(off);
                        int icon = p.getAttributeResourceValue(ns, "icon", 0);
                        if (icon != 0) b.setIcon(android.graphics.drawable.Icon.createWithResource(app(), icon));
                        intents.clear();
                        categories.clear();
                    } else if ("intent".equals(p.getName()) && b != null) {
                        Intent i = Intent.parseIntent(res, p, p);
                        if (i.getAction() == null) i.setAction(Intent.ACTION_VIEW);
                        intents.add(i);
                    } else if ("categories".equals(p.getName()) && b != null) {
                        categories.add(text(res, p, ns, "name"));
                    }
                }
            } catch (Exception e) {
                Log.w(TAG, "shortcuts of " + a.name, e);
            }
        }
        return out;
    }

    private static String text(Resources res, XmlResourceParser p, String ns, String name) {
        int id = p.getAttributeResourceValue(ns, name, 0);
        return id != 0 ? res.getString(id) : p.getAttributeValue(ns, name);
    }

    private static List<ShortcutInfo> load() {
        List<ShortcutInfo> out = new ArrayList<>();
        if (!store().exists()) return out;
        try (DataInputStream in = new DataInputStream(new FileInputStream(store()))) {
            if (in.readInt() != FILE_VERSION) return out;
            for (int n = in.readInt(); n > 0; n--) {
                byte[] b = new byte[in.readInt()];
                in.readFully(b);
                Parcel p = Parcel.obtain();
                p.unmarshall(b, 0, b.length);
                p.setDataPosition(0);
                out.add(ShortcutInfo.CREATOR.createFromParcel(p));
                p.recycle();
            }
        } catch (IOException | RuntimeException e) {
            Log.w(TAG, "saved shortcuts", e);
        }
        return out;
    }

    private void save() {
        List<byte[]> saved = new ArrayList<>();
        for (ShortcutInfo s : all().values()) {
            if (has(s, MANIFEST)) continue;
            Parcel p = Parcel.obtain();
            try {
                ((ShortcutInfo) Hidden.call(s, "clone", REMOVE_ICON)).writeToParcel(p, 0);
                saved.add(p.marshall());
            } catch (RuntimeException e) {  // (something of this process's in its extras)
                Log.w(TAG, "shortcut " + s.getId(), e);
            }
            p.recycle();
        }
        File next = new File(store().getPath() + ".new");
        try (DataOutputStream out = new DataOutputStream(new FileOutputStream(next))) {
            out.writeInt(FILE_VERSION);
            out.writeInt(saved.size());
            for (byte[] b : saved) {
                out.writeInt(b.length);
                out.write(b);
            }
        } catch (IOException e) {
            Log.w(TAG, "shortcuts not saved", e);
            return;
        }
        next.renameTo(store());
        tell();
    }

    /** In the order a launcher shows them: the manifest's, then the others by rank. */
    private List<ShortcutInfo> shown(int flags) {
        List<ShortcutInfo> list = new ArrayList<>();
        for (ShortcutInfo s : all().values()) if (has(s, flags) && s.isEnabled()) list.add(s);
        Collections.sort(list, Comparator.comparingInt(ShortcutInfo::getRank));
        return list;
    }

    /** iOS's quick actions. */
    private void tell() {
        JSONArray items = new JSONArray();
        List<ShortcutInfo> list = shown(MANIFEST);
        list.addAll(shown(DYNAMIC));
        for (ShortcutInfo s : list) {
            CharSequence label = s.getLongLabel() == null || s.getLongLabel().length() > 25 ? s.getShortLabel() : s.getLongLabel();
            if (items.length() == 4) break;
            try {
                items.put(new JSONObject().put("id", s.getId()).put("title", String.valueOf(label)));
            } catch (JSONException e) {
                throw new IllegalStateException(e);
            }
        }
        String now = items.toString();
        if (now.equals(told) || told == null && items.length() == 0 && !store().exists()) return;
        told = now;
        Log.i(TAG, "quick actions " + now);
        HostBridge.shortcuts(now, String.valueOf(app().getApplicationInfo().loadLabel(app().getPackageManager())));
    }

    static void start() {
        synchronized (INSTANCE) {
            INSTANCE.all();
            INSTANCE.tell();
        }
    }

    /** What the user's choice starts, the one below first; none if the shortcut is no more. */
    static Intent[] intents(String url) {
        String id = Uri.decode(url.substring(LINK.length() + 1));
        ShortcutInfo s;
        synchronized (INSTANCE) {
            s = INSTANCE.all().get(id);
        }
        if (s == null || !s.isEnabled()) {
            Log.i(TAG, "no shortcut " + id);
            return new Intent[0];
        }
        Intent[] intents = (Intent[]) Hidden.call(s, "getIntents");
        intents[0].addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK);
        return intents;
    }

    // ---- IShortcutService ----

    private static List<ShortcutInfo> listOf(Object slice) {
        @SuppressWarnings("unchecked") List<ShortcutInfo> list = (List<ShortcutInfo>) Hidden.call(slice, "getList");
        return list;
    }

    private void refuseManifest(Collection<String> ids) {
        for (String id : ids) {
            ShortcutInfo s = all().get(id);
            if (s != null && has(s, MANIFEST)) {
                throw new IllegalArgumentException("Manifest shortcut ID=" + id + " may not be manipulated via APIs");
            }
        }
    }

    private void add(List<ShortcutInfo> list, boolean push) {
        Set<String> ids = new HashSet<>();
        for (ShortcutInfo s : list) {
            ids.add(s.getId());
            if (s.getActivity() == null) Hidden.call(s, "setActivity", new ComponentName(app(), AndroPkgSystem.launchActivity));
            Hidden.call(s, "enforceMandatoryFields", false);
        }
        refuseManifest(ids);
        List<ShortcutInfo> now = shown(DYNAMIC);
        now.removeIf(s -> ids.contains(s.getId()));
        int count = now.size() + list.size() + shown(MANIFEST).size();
        while (push && count > MAX && !now.isEmpty()) {  // (the least important one goes)
            all().remove(now.remove(now.size() - 1).getId());
            count--;
        }
        if (count > MAX) throw new IllegalArgumentException("Max number of dynamic shortcuts exceeded");
        List<ShortcutInfo> ranked = new ArrayList<>(list);  // (of equal rank, the new ones come first)
        ranked.addAll(now);
        Collections.sort(ranked, Comparator.comparingInt(ShortcutInfo::getRank));
        for (ShortcutInfo s : list) {
            ShortcutInfo mine = (ShortcutInfo) Hidden.call(s, "clone", 0);
            ShortcutInfo old = all().remove(s.getId());
            Hidden.call(mine, "addFlags", DYNAMIC | (old != null && has(old, CACHED) ? CACHED : 0));
            all().put(s.getId(), mine);
        }
        int rank = 0;
        for (ShortcutInfo s : ranked) Hidden.call(all().get(s.getId()), "setRank", rank++);
        save();
    }

    public synchronized boolean setDynamicShortcuts(String pkg, Object slice, int user) {
        List<ShortcutInfo> list = listOf(slice);
        List<ShortcutInfo> old = shown(DYNAMIC);
        for (ShortcutInfo s : old) all().remove(s.getId());
        try {
            add(list, false);
        } catch (RuntimeException e) {
            for (ShortcutInfo s : old) all().put(s.getId(), s);
            throw e;
        }
        return true;
    }

    public synchronized boolean addDynamicShortcuts(String pkg, Object slice, int user) {
        add(listOf(slice), false);
        return true;
    }

    public synchronized void pushDynamicShortcut(String pkg, ShortcutInfo s, int user) {
        add(Collections.singletonList(s), true);
    }

    private void remove(Collection<String> ids) {
        refuseManifest(ids);
        for (String id : ids) all().remove(id);
        save();
    }

    public synchronized void removeDynamicShortcuts(String pkg, List<String> ids, int user) { remove(ids); }
    public synchronized void removeLongLivedShortcuts(String pkg, List<String> ids, int user) { remove(ids); }
    // (A disabled one stays only where the user has pinned it.)
    public synchronized void disableShortcuts(String pkg, List<String> ids, CharSequence message, int resId, int user) { remove(ids); }
    public synchronized void enableShortcuts(String pkg, List<String> ids, int user) { refuseManifest(ids); }

    public synchronized void removeAllDynamicShortcuts(String pkg, int user) {
        all().values().removeIf(s -> !has(s, MANIFEST));
        save();
    }

    public synchronized boolean updateShortcuts(String pkg, Object slice, int user) {
        List<ShortcutInfo> list = listOf(slice);
        List<String> ids = new ArrayList<>();
        for (ShortcutInfo s : list) ids.add(s.getId());
        refuseManifest(ids);
        for (ShortcutInfo s : list) {
            ShortcutInfo mine = all().get(s.getId());
            if (mine != null) Hidden.call(mine, "copyNonNullFieldsFrom", s);
        }
        save();
        return true;
    }

    public synchronized Object getShortcuts(String pkg, int match, int user) {
        List<ShortcutInfo> out = new ArrayList<>();
        for (ShortcutInfo s : all().values()) {
            boolean wanted = (match & MATCH_MANIFEST) != 0 && has(s, MANIFEST) || (match & MATCH_DYNAMIC) != 0 && has(s, DYNAMIC)
                    || (match & MATCH_CACHED) != 0 && has(s, CACHED);
            if (!wanted) continue;
            ShortcutInfo copy = (ShortcutInfo) Hidden.call(s, "clone", REMOVE_FOR_CREATOR);
            Hidden.call(copy, "addFlags", RETURNED_BY_SERVICE);
            out.add(copy);
        }
        return Hidden.newInstance(Hidden.cls("android.content.pm.ParceledListSlice"), out);
    }

    public int getMaxShortcutCountPerActivity(String pkg, int user) { return MAX; }
    public int getRemainingCallCount(String pkg, int user) { return 10; }
    public long getRateLimitResetTime(String pkg, int user) { return System.currentTimeMillis() + 24 * 3600 * 1000L; }
    public int getIconMaxDimensions(String pkg, int user) { return Math.round(96 * app().getResources().getDisplayMetrics().density); }

    public boolean isRequestPinItemSupported(int user, int type) { return false; }
    public void requestPinShortcut(String pkg, ShortcutInfo s, IntentSender result, int user, Object future) {
        Hidden.call(future, "complete", "false");
    }
    public void createShortcutResultIntent(String pkg, ShortcutInfo s, int user, Object future) {
        Hidden.call(future, "complete", new Intent());
    }
    public Object getShareTargets(String pkg, IntentFilter filter, int user) {
        return Hidden.newInstance(Hidden.cls("android.content.pm.ParceledListSlice"), new ArrayList<>());
    }
}
