package dev.andropkg.system;

import android.content.pm.FeatureInfo;
import java.util.ArrayList;
import java.util.List;

/** PackageManager's features of the device: what an iPhone has and andropkg provides. */
final class SystemFeatures {
    private static final String[] ALWAYS = {
        "android.hardware.audio.output", "android.hardware.faketouch", "android.hardware.microphone",
        "android.hardware.ram.normal", "android.hardware.screen.landscape", "android.hardware.screen.portrait",
        "android.hardware.touchscreen", "android.hardware.touchscreen.multitouch",
        "android.hardware.touchscreen.multitouch.distinct", "android.hardware.touchscreen.multitouch.jazzhand",
        "android.hardware.wifi", "android.software.input_methods", "android.software.webview",
    };
    private static final String[] CAMERA = {
        "android.hardware.camera", "android.hardware.camera.any", "android.hardware.camera.autofocus",
        "android.hardware.camera.flash", "android.hardware.camera.front",
    };

    static boolean has(String name) {
        for (String f : ALWAYS) if (f.equals(name)) return true;
        return CameraServiceImpl.hasFeature(name);
    }

    static Object list() {
        List<FeatureInfo> all = new ArrayList<>();
        for (String f : ALWAYS) add(all, f);
        for (String f : CAMERA) if (CameraServiceImpl.hasFeature(f)) add(all, f);
        FeatureInfo gl = new FeatureInfo();  // (without a name: the OpenGL ES version)
        gl.reqGlEsVersion = 0x30000;
        all.add(gl);
        return Hidden.newInstance(Hidden.cls("android.content.pm.ParceledListSlice"), all);
    }

    private static void add(List<FeatureInfo> to, String name) {
        FeatureInfo f = new FeatureInfo();
        f.name = name;
        to.add(f);
    }
}
