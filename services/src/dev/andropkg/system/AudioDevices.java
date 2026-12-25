package dev.andropkg.system;

import android.media.AudioFormat;
import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/**
 * What sound comes out of and goes into: iOS's ports (runtime/media/audio_session.mm) as the devices of Android's
 * AudioSystem, which AudioManager.getDevices() and AudioDeviceCallback are made of.
 */
final class AudioDevices {
    private AudioDevices() {}

    // AudioSystem.DEVICE_OUT_*, and DEVICE_IN_* with this bit.
    static final int IN = 0x80000000, EARPIECE = 0x1, SPEAKER = 0x2, WIRED_HEADSET = 0x4, WIRED_HEADPHONE = 0x8,
            SCO_HEADSET = 0x20, A2DP = 0x80, HDMI = 0x400, USB_DEVICE = 0x4000, LINE = 0x20000, IP = 0x800000,
            USB_HEADSET = 0x4000000, BLE_HEADSET = 0x20000000,
            BUILTIN_MIC = IN | 0x4, IN_SCO_HEADSET = IN | 0x8, IN_WIRED_HEADSET = IN | 0x10, IN_USB_DEVICE = IN | 0x1000,
            IN_LINE = IN | 0x8000, IN_USB_HEADSET = IN | 0x2000000, IN_BLE_HEADSET = IN | 0x20000000;

    static final class Device {
        final int id, type;
        final boolean output, current;
        final String address, name;

        Device(int id, int type, boolean output, boolean current, String address, String name) {
            this.id = id;
            this.type = type;
            this.output = output;
            this.current = current;
            this.address = address;
            this.name = name;
        }

        boolean bluetooth() { return is(type, SCO_HEADSET, A2DP, BLE_HEADSET, IN_SCO_HEADSET, IN_BLE_HEADSET); }
        boolean wired() {
            return is(type, WIRED_HEADSET, WIRED_HEADPHONE, USB_HEADSET, IN_WIRED_HEADSET, IN_USB_HEADSET);
        }
    }

    static boolean is(int type, int... types) {
        for (int t : types) if (t == type) return true;
        return false;
    }

    /** A phone with nothing plugged in (before the host can be asked). */
    private static final String PLAIN = "1\tout\t0\tReceiver\t\t\n2\tout\t1\tSpeaker\t\t\n3\tin\t1\tMicrophoneBuiltIn\t\t\n";

    static List<Device> all() {
        String[] lines = AudioServiceImpl.devices(PLAIN).split("\n");
        boolean headsetMic = false, usbMic = false;
        for (String line : lines) {
            String[] f = line.split("\t", 6);
            if (!f[1].equals("in")) continue;
            headsetMic |= f[3].equals("MicrophoneWired");
            usbMic |= f[3].equals("USBAudio");
        }
        List<Device> all = new ArrayList<>();
        for (String line : lines) {
            String[] f = line.split("\t", 6);
            boolean output = f[1].equals("out");
            int type = output ? outputType(f[3], headsetMic, usbMic) : inputType(f[3]);
            String address = "";
            if (type == BUILTIN_MIC) address = "bottom";
            else if (f[4].indexOf(':') > 0 && f[4].length() >= 17) address = "XX:XX:XX:XX:" + f[4].substring(12, 17);
            all.add(new Device(Integer.parseInt(f[0]), type, output, f[2].equals("1"), address, f[5]));
        }
        return all;
    }

    private static int outputType(String port, boolean headsetMic, boolean usbMic) {
        switch (port) {
            case "Receiver": return EARPIECE;
            case "Headphones": return headsetMic ? WIRED_HEADSET : WIRED_HEADPHONE;
            case "BluetoothA2DPOutput": return A2DP;
            case "BluetoothHFP": case "CarAudio": return SCO_HEADSET;
            case "BluetoothLE": return BLE_HEADSET;
            case "HDMIOutput": case "DisplayPort": case "ThunderboltOutput": return HDMI;
            case "AirPlay": return IP;
            case "LineOut": return LINE;
            case "USBAudio": return usbMic ? USB_HEADSET : USB_DEVICE;
            default: return SPEAKER;
        }
    }

    private static int inputType(String port) {
        switch (port) {
            case "MicrophoneWired": return IN_WIRED_HEADSET;
            case "BluetoothHFP": case "CarAudio": return IN_SCO_HEADSET;
            case "BluetoothLE": return IN_BLE_HEADSET;
            case "LineIn": return IN_LINE;
            case "USBAudio": return IN_USB_HEADSET;
            default: return BUILTIN_MIC;
        }
    }

    static Device byId(int id) {
        for (Device d : all()) if (d.id == id) return d;
        return null;
    }

    /** The output in use. */
    static Device output() {
        Device speaker = null;
        for (Device d : all()) {
            if (d.output && d.current) return d;
            if (d.type == SPEAKER) speaker = d;
        }
        return speaker;
    }

    // ---- AudioSystem's natives (runtime/media/audio_track.mm hands them on) ------------------------

    private static volatile int generation = 1;

    private static int listPorts(ArrayList<Object> out, int[] gen) {
        gen[0] = generation;
        for (Device d : all()) out.add(port(d));
        return 0;
    }

    private static int listPatches(ArrayList<Object> out, int[] gen) {
        gen[0] = generation;
        return 0;
    }

    private static Object port(Device d) {
        int[] rates = d.output ? new int[] {44100, 48000}
                : new int[] {8000, 11025, 12000, 16000, 22050, 24000, 32000, 44100, 48000};
        int[] masks = !d.output ? new int[] {AudioFormat.CHANNEL_IN_MONO, AudioFormat.CHANNEL_IN_STEREO}
                : is(d.type, EARPIECE, SCO_HEADSET) ? new int[] {AudioFormat.CHANNEL_OUT_MONO}
                : new int[] {AudioFormat.CHANNEL_OUT_MONO, AudioFormat.CHANNEL_OUT_STEREO};
        List<Object> profiles = new ArrayList<>();
        for (int format : new int[] {AudioFormat.ENCODING_PCM_16BIT, AudioFormat.ENCODING_PCM_FLOAT}) {
            profiles.add(Hidden.newInstance(Hidden.cls("android.media.AudioProfile"), format, rates, masks, new int[0], 0));
        }
        Object handle = Hidden.newInstance(Hidden.cls("android.media.AudioHandle"), d.id);
        Object gains = java.lang.reflect.Array.newInstance(Hidden.cls("android.media.AudioGain"), 0);
        return Hidden.newInstance(Hidden.cls("android.media.AudioDevicePort"), handle, d.name, profiles, gains, d.type,
                d.address, new int[0], new int[0], Collections.emptyList());
    }

    /** AudioSystem.getDeviceConnectionState: 1 (DEVICE_STATE_AVAILABLE) or 0. */
    private static int connectionState(int type) {
        for (Device d : all()) if (d.type == type) return 1;
        return 0;
    }

    /** AudioSystem.getDevicesForAttributes: where a sound of this kind comes out now. */
    private static int forAttributes(Object attributes, Object[] out) {
        Device d = output();
        if (d == null || out.length == 0) return 0;
        out[0] = Hidden.newInstance(Hidden.cls("android.media.AudioDeviceAttributes"), d.type, d.address, d.name);
        return 1;
    }

    // AudioPortEventHandler: what makes AudioManager read the list again, and tell the AudioDeviceCallbacks.
    private static Object eventHandler;

    private static synchronized int setEventHandler(Object weakThis) {
        eventHandler = weakThis;
        return 0;
    }

    static void changed() {
        Object handler;
        synchronized (AudioDevices.class) {
            generation++;
            handler = eventHandler;
        }
        if (handler == null || ((WeakReference<?>) handler).get() == null) return;
        Hidden.callStatic(Hidden.cls("android.media.AudioPortEventHandler"), "postEventFromNative", handler,
                1 /* AUDIOPORT_EVENT_PORT_LIST_UPDATED */, 0, 0, null);
    }

    static int[] ids(List<Device> devices) {
        int[] ids = new int[devices.size()];
        Arrays.setAll(ids, i -> devices.get(i).id);
        return ids;
    }
}
