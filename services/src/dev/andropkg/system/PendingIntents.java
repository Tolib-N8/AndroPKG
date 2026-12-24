package dev.andropkg.system;

import android.app.PendingIntent;
import android.content.Intent;
import android.os.Bundle;
import android.os.IBinder;
import android.os.Parcel;
import android.os.Process;
import android.util.Log;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;

/**
 * PendingIntents (IIntentSender) of the app, as ActivityManagerService's PendingIntentController
 * keeps them: one sender per (type, intent, requestCode), with FLAG_NO_CREATE / CANCEL_CURRENT /
 * UPDATE_CURRENT / ONE_SHOT / IMMUTABLE. Sending starts the activity or service, or broadcasts.
 */
final class PendingIntents {
    private static final String TAG = "andropkg";
    static final int TYPE_BROADCAST = 1, TYPE_ACTIVITY = 2, TYPE_SERVICE = 4, TYPE_FOREGROUND_SERVICE = 5;
    private static final int FLAG_ONE_SHOT = 1 << 30, FLAG_NO_CREATE = 1 << 29, FLAG_CANCEL_CURRENT = 1 << 28,
            FLAG_UPDATE_CURRENT = 1 << 27, FLAG_IMMUTABLE = 1 << 26;

    private static final class Key {
        final int type;
        final Intent.FilterComparison intent;
        final int requestCode;

        Key(int type, Intent intent, int requestCode) {
            this.type = type;
            this.intent = new Intent.FilterComparison(intent);
            this.requestCode = requestCode;
        }

        @Override public boolean equals(Object o) {
            return o instanceof Key && ((Key) o).type == type && ((Key) o).requestCode == requestCode
                    && ((Key) o).intent.equals(intent);
        }

        @Override public int hashCode() {
            return Objects.hash(type, intent, requestCode);
        }
    }

    /** android.content.IIntentSender. */
    final class Sender {
        final Key key;
        final Intent[] intents;
        final int flags;
        Object iface;
        boolean canceled;

        Sender(Key key, Intent[] intents, int flags) {
            this.key = key;
            this.intents = intents;
            this.flags = flags;
        }

        // send(int code, Intent intent, String resolvedType, IBinder whitelistToken,
        //      IIntentReceiver finishedReceiver, String requiredPermission, Bundle options)
        public void send(int code, Intent fillIn, String resolvedType, IBinder whitelistToken, Object finishedReceiver,
                String requiredPermission, Bundle options) {
            PendingIntents.this.send(this, code, fillIn, finishedReceiver);
        }
    }

    private final Map<Key, Sender> senders = new HashMap<>();
    private final Broadcasts broadcasts;
    private final ActiveServices services;

    PendingIntents(Broadcasts broadcasts, ActiveServices services) {
        this.broadcasts = broadcasts;
        this.services = services;
    }

    synchronized Object get(int type, Intent[] intents, int requestCode, int flags) {
        if (intents == null || intents.length == 0) return null;
        Intent last = intents[intents.length - 1];
        Key key = new Key(type, last, requestCode);
        Sender s = senders.get(key);
        if (s != null && (flags & FLAG_CANCEL_CURRENT) != 0) {
            s.canceled = true;
            senders.remove(key);
            s = null;
        }
        if (s != null) {
            if ((flags & FLAG_UPDATE_CURRENT) != 0) s.intents[s.intents.length - 1].replaceExtras(last.getExtras());
            return s.iface;
        }
        if ((flags & FLAG_NO_CREATE) != 0) return null;
        Intent[] copy = new Intent[intents.length];
        for (int i = 0; i < intents.length; i++) copy[i] = new Intent(intents[i]);
        s = new Sender(key, copy, flags);
        s.iface = LocalService.create("android.content.IIntentSender", s).iface;
        senders.put(key, s);
        return s.iface;
    }

    private Sender find(Object target) {
        if (target == null) return null;
        IBinder b = ((android.os.IInterface) target).asBinder();
        synchronized (this) {
            for (Sender s : senders.values()) {
                if (((android.os.IInterface) s.iface).asBinder() == b) return s;
            }
        }
        return null;
    }

    int send(Object target, int code, Intent fillIn, Object finishedReceiver) {
        Sender s = find(target);
        return s == null ? -96 /* START_CANCELED */ : send(s, code, fillIn, finishedReceiver);
    }

    /** Activity.startIntentSenderForResult: as the activity itself would start it. Returns what startActivity does. */
    int start(Object target, Intent fillIn, IBinder resultTo, String resultWho, int requestCode, int flagsMask, int flags) {
        Sender s = find(target);
        if (s != null && s.key.type == TYPE_ACTIVITY && flagsMask != 0) {
            fillIn = fillIn == null ? new Intent() : new Intent(fillIn);
            fillIn.addFlags(flags & flagsMask);
        }
        return s == null ? -96 : send(s, 0, fillIn, null, resultTo, resultWho, requestCode);
    }

    int send(Sender s, int code, Intent fillIn, Object finishedReceiver) {
        return send(s, code, fillIn, finishedReceiver, null, null, -1);
    }

    private int send(Sender s, int code, Intent fillIn, Object finishedReceiver, IBinder resultTo, String resultWho, int requestCode) {
        if (s.canceled) return -96;
        int started = 0;
        Intent intent = new Intent(s.intents[s.intents.length - 1]);
        if (fillIn != null && (s.flags & FLAG_IMMUTABLE) == 0) intent.fillIn(fillIn, 0);
        if ((s.flags & FLAG_ONE_SHOT) != 0) cancel(s.iface);
        Log.i(TAG, "pending intent sent: type " + s.key.type + " " + intent);
        switch (s.key.type) {
            case TYPE_BROADCAST:
                broadcasts.send(intent, false, finishedReceiver);
                return 0;
            case TYPE_ACTIVITY:
                for (int i = 0; i < s.intents.length; i++) {
                    boolean last = i == s.intents.length - 1;
                    Intent a = last ? intent : s.intents[i];
                    started = AndroPkgSystem.startActivity(new Intent(a), a.getType(), last ? resultTo : null,
                            last ? resultWho : null, last ? requestCode : -1);
                }
                break;
            case TYPE_SERVICE:
            case TYPE_FOREGROUND_SERVICE:
                services.start(intent);
                break;
            default:
                break;
        }
        if (finishedReceiver != null) {
            Hidden.call(finishedReceiver, "performReceive", intent, 0, null, null, false, false, 0);
        }
        return resultTo == null ? 0 : started;
    }

    synchronized void cancel(Object target) {
        Sender s = find(target);
        if (s == null) return;
        s.canceled = true;
        senders.remove(s.key);
    }

    /** TYPE_*, or -1 if it is canceled. */
    int typeOf(PendingIntent p) {
        Sender s = p == null ? null : find(Hidden.call(p, "getTarget"));
        return s == null ? -1 : s.key.type;
    }

    /** One as bytes, for alarms and notifications that outlive the process; null if there is none or it cannot be kept. */
    byte[] keep(PendingIntent pending) {
        Sender s = pending == null ? null : find(Hidden.call(pending, "getTarget"));
        if (s == null) return null;
        Parcel p = Parcel.obtain();
        try {
            p.writeInt(s.key.type);
            p.writeInt(s.key.requestCode);
            p.writeInt(s.flags);
            p.writeTypedArray(s.intents, 0);
            return p.marshall();
        } catch (RuntimeException e) {  // (a binder or a file among the extras)
            Log.w(TAG, "pending intent not kept: " + s.intents[s.intents.length - 1] + ": " + e);
            return null;
        } finally {
            p.recycle();
        }
    }

    /** ... and back: the same one if it is still there. */
    PendingIntent restore(byte[] kept) {
        if (kept == null) return null;
        Parcel p = Parcel.obtain();
        try {
            p.unmarshall(kept, 0, kept.length);
            p.setDataPosition(0);
            int type = p.readInt(), request = p.readInt(), flags = p.readInt();
            Intent[] intents = p.createTypedArray(Intent.CREATOR);
            for (Intent i : intents) i.setExtrasClassLoader(SystemIntents.app().getClassLoader());
            flags &= ~(FLAG_NO_CREATE | FLAG_CANCEL_CURRENT | FLAG_UPDATE_CURRENT);
            return (PendingIntent) Hidden.newInstance(PendingIntent.class, get(type, intents, request, flags));
        } catch (RuntimeException e) {
            Log.w(TAG, "kept pending intent unreadable", e);
            return null;
        } finally {
            p.recycle();
        }
    }

    Intent intentOf(Object target) {
        Sender s = find(target);
        return s == null ? null : new Intent(s.intents[s.intents.length - 1]);
    }

    /** ActivityManager.PendingIntentInfo(creatorPackage, creatorUid, immutable, type). */
    Object infoOf(Object target) {
        Sender s = find(target);
        if (s == null) return null;
        return Hidden.newInstance(Hidden.cls("android.app.ActivityManager$PendingIntentInfo"),
                AndroPkgSystem.appInfo.packageName, Process.myUid(), (s.flags & FLAG_IMMUTABLE) != 0, s.key.type);
    }
}
