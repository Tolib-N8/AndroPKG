package dev.andropkg.system;

import android.graphics.Typeface;
import android.os.SharedMemory;
import android.system.ErrnoException;
import android.system.Os;
import android.util.ArrayMap;
import android.util.Log;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.util.Map;

/**
 * The system's fonts as Android's font service hands them to every app: read, sorted and measured, so that no app does
 * it anew when it starts (200 files to open). scripts/start-files.sh writes the file on the Mac.
 */
public final class FontMap {
    private static final String FILE = "/system/etc/andropkg-fontmap.bin";

    /**
     * As Typeface.setSystemFontMap() does with the memory that Android's font service shares. Afterwards that does nothing
     * when an application is bound; if this fails, it reads fonts.xml and all fonts itself.
     */
    static void install() {
        if (System.getenv("ANDROPKG_NO_FONTMAP") != null) return;
        try (FileInputStream in = new FileInputStream(FILE)) {
            // (Mapped for good: the fonts' tables stay in it.)
            ByteBuffer map = in.getChannel().map(FileChannel.MapMode.READ_ONLY, 0, in.getChannel().size());
            map.order(ByteOrder.BIG_ENDIAN);
            // (The class reads fonts.xml when it is initialized, only to load a few files early.)
            Os.setenv("ANDROPKG_FONTS_XML", "/system/etc/andropkg-nofonts.xml", true);
            try {
                Class.forName("android.graphics.Typeface");
            } finally {
                Os.unsetenv("ANDROPKG_FONTS_XML");
            }
            Map<String, Typeface> fonts = new ArrayMap<>();
            Hidden.callStatic(Typeface.class, "deserializeFontMap", map, fonts);
            // (There are two of one parameter: this one takes the map, the other the shared memory.)
            Method set = Typeface.class.getDeclaredMethod("setSystemFontMap", Map.class);
            set.setAccessible(true);
            set.invoke(null, fonts);
            Hidden.setStaticField(Typeface.class, "sSystemFontMapBuffer", map);
        } catch (IOException | ErrnoException | ReflectiveOperationException | RuntimeException e) {
            Log.w(AndroPkgSystem.TAG, "no prepared fonts: " + e);
        }
    }

    /** main(file): writes it. */
    @SuppressWarnings("unchecked")
    public static void main(String[] args) throws Exception {
        Hidden.callStatic(Typeface.class, "loadPreinstalledSystemFontMap");
        Map<String, Typeface> fonts = (Map<String, Typeface>) Hidden.callStatic(Typeface.class, "getSystemFontMap");
        SharedMemory memory = (SharedMemory) Hidden.callStatic(Typeface.class, "serializeFontMap", fonts);
        ByteBuffer from = memory.mapReadOnly();
        byte[] bytes = new byte[memory.getSize()];
        from.get(bytes);
        try (FileOutputStream out = new FileOutputStream(args[0])) {
            out.write(bytes);
        }
        System.out.println(fonts.size() + " typefaces, " + bytes.length + " bytes");
        System.exit(0);
    }
}
