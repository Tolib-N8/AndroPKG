package dev.andropkg.system;

import android.content.ComponentName;
import android.content.Intent;
import android.content.pm.ComponentInfo;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.util.AtomicFile;
import android.util.Log;
import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Which of the app's components are on: as the manifest has it (android:enabled), or as the app has set it since
 * (PackageManager.setComponentEnabledSetting), which lasts. What is off is not found, not started and told nothing.
 */
final class ComponentStates {
    private static final String TAG = "andropkg-pm";
    private static final String APP = "";  // the key of the application's own state

    private ComponentStates() {}

    private static Map<String, Integer> states;  // by class name; those that are not as in the manifest

    private static AtomicFile store() { return new AtomicFile(new File(AndroPkgSystem.dataDir, "andropkg_components")); }

    private static Map<String, Integer> states() {
        if (states != null) return states;
        states = new HashMap<>();
        AtomicFile store = store();
        if (!store.getBaseFile().exists()) return states;
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(store.readFully()))) {
            for (int n = in.readInt(); n > 0; n--) states.put(in.readUTF(), in.readInt());
        } catch (IOException e) {
            Log.w(TAG, "the components' states are lost", e);
        }
        return states;
    }

    private static void save() {
        AtomicFile store = store();
        FileOutputStream out = null;
        try {
            out = store.startWrite();
            DataOutputStream data = new DataOutputStream(out);
            data.writeInt(states.size());
            for (Map.Entry<String, Integer> e : states.entrySet()) {
                data.writeUTF(e.getKey());
                data.writeInt(e.getValue());
            }
            data.flush();
            store.finishWrite(out);
        } catch (IOException e) {
            if (out != null) store.failWrite(out);
            Log.w(TAG, "the components' states are not kept", e);
        }
    }

    /** PackageManager.COMPONENT_ENABLED_STATE_*. */
    static synchronized int get(String className) {
        Integer state = states().get(className);
        return state == null ? PackageManager.COMPONENT_ENABLED_STATE_DEFAULT : state;
    }

    static int getApplication() { return get(APP); }

    static boolean isOn(ComponentInfo info) {
        int state = get(info.name);
        return state == PackageManager.COMPONENT_ENABLED_STATE_DEFAULT ? info.enabled
                : state == PackageManager.COMPONENT_ENABLED_STATE_ENABLED;
    }

    /** Whether one who asks with these PackageManager flags is to see it. */
    static boolean matches(ComponentInfo info, long flags) {
        return (flags & PackageManager.MATCH_DISABLED_COMPONENTS) != 0 || isOn(info);
    }

    static void setApplication(int state, int flags) {
        Map<String, Integer> one = new HashMap<>();
        one.put(APP, state);
        set(one, flags);
    }

    static void set(ComponentName c, int state, int flags) {
        Map<String, Integer> one = new HashMap<>();
        one.put(own(c), state);
        set(one, flags);
    }

    static void set(List<PackageManager.ComponentEnabledSetting> settings) {
        Map<String, Integer> all = new LinkedHashMap<>();
        int flags = PackageManager.DONT_KILL_APP;
        for (PackageManager.ComponentEnabledSetting s : settings) {
            all.put(own(s.getComponentName()), s.getEnabledState());
            flags &= s.getEnabledFlags();
        }
        set(all, flags);
    }

    private static String own(ComponentName c) {
        String pkg = AndroPkgSystem.appInfo.packageName;
        if (!pkg.equals(c.getPackageName())) {
            throw new SecurityException("Attempt to change component state; component=" + c.flattenToShortString());
        }
        for (String kind : new String[] {"activities", "receivers", "services", "providers"}) {
            for (ComponentInfo i : AndroPkgSystem.<ComponentInfo>infos(kind, PackageManager.MATCH_DISABLED_COMPONENTS)) {
                if (i.name.equals(c.getClassName())) return i.name;
            }
        }
        throw new IllegalArgumentException("Component class " + c.getClassName() + " does not exist in " + pkg);
    }

    private static void set(Map<String, Integer> wanted, int flags) {
        Map<String, Integer> changed = new LinkedHashMap<>();
        synchronized (ComponentStates.class) {
            for (Map.Entry<String, Integer> e : wanted.entrySet()) {
                int state = e.getValue();
                if (state < 0 || state > PackageManager.COMPONENT_ENABLED_STATE_DISABLED_UNTIL_USED) {
                    throw new IllegalArgumentException("Invalid new component state: " + state);
                }
                if (get(e.getKey()) == state) continue;
                if (state == PackageManager.COMPONENT_ENABLED_STATE_DEFAULT) states.remove(e.getKey());
                else states.put(e.getKey(), state);
                changed.put(e.getKey().equals(APP) ? AndroPkgSystem.appInfo.packageName : e.getKey(), state);
            }
            if (changed.isEmpty()) return;
            save();
        }
        Log.i(TAG, "components are set: " + changed);
        String[] names = changed.keySet().toArray(new String[0]);
        AndroPkgSystem.broadcasts().send(new Intent(Intent.ACTION_PACKAGE_CHANGED, Uri.fromParts("package", AndroPkgSystem.appInfo.packageName, null))
                .putExtra(Intent.EXTRA_CHANGED_COMPONENT_NAME, names[0])
                .putExtra(Intent.EXTRA_CHANGED_COMPONENT_NAME_LIST, names)
                .putExtra(Intent.EXTRA_DONT_KILL_APP, (flags & PackageManager.DONT_KILL_APP) != 0)
                .putExtra(Intent.EXTRA_UID, AndroPkgSystem.appInfo.uid), false, null);
    }
}
