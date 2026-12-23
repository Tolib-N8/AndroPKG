package dev.andropkg.system;

import android.os.ParcelFileDescriptor;
import java.io.File;
import java.io.FileNotFoundException;

/** android.view.IGraphicsStats: a place for a HardwareRenderer's frame statistics, which nobody reads. */
final class GraphicsStatsImpl {
    public ParcelFileDescriptor requestBufferForProcess(String packageName, Object token) throws FileNotFoundException {
        return ParcelFileDescriptor.open(new File("/dev/null"), ParcelFileDescriptor.MODE_READ_WRITE);
    }
}
