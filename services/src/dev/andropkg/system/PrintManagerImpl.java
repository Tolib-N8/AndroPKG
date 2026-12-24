package dev.andropkg.system;

import android.app.PendingIntent;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.os.CancellationSignal;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.print.PageRange;
import android.print.PrintAttributes;
import android.print.PrintAttributes.Margins;
import android.print.PrintAttributes.MediaSize;
import android.print.PrintAttributes.Resolution;
import android.print.PrintDocumentAdapter;
import android.print.PrintDocumentInfo;
import android.print.PrintJobId;
import android.print.PrintJobInfo;
import android.util.Log;
import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * android.print.IPrintManager with iOS's print screen in the place of Android's print spooler:
 * the app lays its document out for the paper and writes it as a PDF, which iOS shows and prints.
 * The user chooses printer, pages and copies there; other paper than the document's is scaled to.
 */
final class PrintManagerImpl {
    static final PrintManagerImpl INSTANCE = new PrintManagerImpl();
    private static final String TAG = "andropkg-print";
    /** PrintManager.ACTION_PRINT_DIALOG: the spooler's activity, which PrintManager starts. */
    static final String ACTION = "android.print.PRINT_DIALOG";
    static final String PACKAGE = "com.android.printspooler";
    private static final long PATIENCE_MIN = 5;

    private final class Job {
        final PrintJobInfo info;
        final Object adapter;  // android.print.IPrintDocumentAdapter
        File file;
        String error;

        Job(PrintJobInfo info, Object adapter) {
            this.info = info;
            this.adapter = adapter;
        }
    }

    private final Map<PrintJobId, Job> jobs = new LinkedHashMap<>();
    private final List<Object> listeners = new ArrayList<>();

    private PrintManagerImpl() {}

    // ---- android.print.IPrintManager ----

    public Bundle print(String name, Object adapter, PrintAttributes attributes, String pkg, int appId, int user) {
        PrintJobInfo info = (PrintJobInfo) Hidden.newInstance(PrintJobInfo.class);
        PrintJobId id = (PrintJobId) Hidden.newInstance(PrintJobId.class);
        Hidden.call(info, "setId", id);
        Hidden.call(info, "setLabel", name);
        Hidden.call(info, "setAppId", appId);
        Hidden.call(info, "setAttributes", complete(attributes));
        Hidden.call(info, "setState", PrintJobInfo.STATE_CREATED);
        Hidden.call(info, "setCopies", 1);
        Hidden.call(info, "setCreationTime", System.currentTimeMillis());
        synchronized (this) {
            jobs.put(id, new Job(info, adapter));
        }
        Intent dialog = new Intent(ACTION).setPackage(PACKAGE).setData(Uri.fromParts("printjob", key(id), null));
        PendingIntent start = PendingIntent.getActivity(SystemIntents.app(), 0, dialog,
                PendingIntent.FLAG_ONE_SHOT | PendingIntent.FLAG_CANCEL_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        Bundle result = new Bundle();
        result.putParcelable("android.print.intent.extra.EXTRA_PRINT_JOB", copy(info));
        result.putParcelable("android.print.intent.extra.EXTRA_PRINT_DIALOG_INTENT", start.getIntentSender());
        return result;
    }

    public synchronized List<PrintJobInfo> getPrintJobInfos(int appId, int user) {
        List<PrintJobInfo> all = new ArrayList<>();
        for (Job j : jobs.values()) all.add(copy(j.info));
        return all;
    }

    public synchronized PrintJobInfo getPrintJobInfo(PrintJobId id, int appId, int user) {
        Job j = jobs.get(id);
        return j == null ? null : copy(j.info);
    }

    /** (iOS's queue keeps what it has got.) */
    public void cancelPrintJob(PrintJobId id, int appId, int user) {
        Job j = job(id);
        if (j != null && (!ended(j) || j.info.getState() == PrintJobInfo.STATE_FAILED)) state(j, PrintJobInfo.STATE_CANCELED);
    }

    public void restartPrintJob(PrintJobId id, int appId, int user) {
        Job j = job(id);
        if (j == null || j.info.getState() != PrintJobInfo.STATE_FAILED || j.file == null) return;
        state(j, PrintJobInfo.STATE_CREATED);
        SystemIntents.Request r = screen(j);
        SystemIntents.show(r, r.answer::result);
    }

    public synchronized void addPrintJobStateChangeListener(Object listener, int appId, int user) { listeners.add(listener); }

    public synchronized void removePrintJobStateChangeListener(Object listener, int user) {
        android.os.IBinder b = ((android.os.IInterface) listener).asBinder();
        listeners.removeIf(l -> ((android.os.IInterface) l).asBinder() == b);
    }

    public List<Object> getPrintServices(int flags, int user) { return new ArrayList<>(); }

    // ---- jobs ----

    private synchronized Job job(PrintJobId id) { return jobs.get(id); }

    private static String key(PrintJobId id) { return (String) Hidden.call(id, "flattenToString"); }

    private static PrintJobInfo copy(PrintJobInfo info) { return (PrintJobInfo) Hidden.newInstance(PrintJobInfo.class, info); }

    private static boolean ended(Job j) {
        int s = j.info.getState();
        return s == PrintJobInfo.STATE_COMPLETED || s == PrintJobInfo.STATE_FAILED || s == PrintJobInfo.STATE_CANCELED;
    }

    private void state(Job j, int state) {
        List<Object> tell;
        synchronized (this) {
            if (j.info.getState() == state) return;
            Hidden.call(j.info, "setState", state);
            tell = new ArrayList<>(listeners);
        }
        Log.i(TAG, "\"" + j.info.getLabel() + "\": state " + state);
        for (Object l : tell) Hidden.call(l, "onPrintJobStateChanged", j.info.getId());
        if (state == PrintJobInfo.STATE_COMPLETED || state == PrintJobInfo.STATE_CANCELED) {
            if (j.file != null) j.file.delete();
        }
    }

    /** What the app left open, as the spooler has it for a printer it does not know yet. */
    private static PrintAttributes complete(PrintAttributes a) {
        MediaSize size = a == null ? null : a.getMediaSize();
        if (size == null || size.equals(MediaSize.UNKNOWN_PORTRAIT)) size = usual();
        else if (size.equals(MediaSize.UNKNOWN_LANDSCAPE)) size = usual().asLandscape();
        PrintAttributes.Builder b = new PrintAttributes.Builder().setMediaSize(size)
                .setResolution(a != null && a.getResolution() != null ? a.getResolution() : new Resolution("300", "300 dpi", 300, 300))
                .setMinMargins(a != null && a.getMinMargins() != null ? a.getMinMargins() : new Margins(200, 200, 200, 200))
                .setColorMode(a != null && a.getColorMode() != 0 ? a.getColorMode() : PrintAttributes.COLOR_MODE_COLOR);
        b.setDuplexMode(a != null && a.getDuplexMode() != 0 ? a.getDuplexMode() : PrintAttributes.DUPLEX_MODE_NONE);
        return b.build();
    }

    /** The paper of the user's country. */
    private static MediaSize usual() {
        List<String> letter = Arrays.asList("US", "CA", "MX", "PH", "CL", "CO", "CR", "GT", "NI", "PA", "PR", "SV", "VE", "DO", "BZ");
        return letter.contains(Locale.getDefault().getCountry()) ? MediaSize.NA_LETTER : MediaSize.ISO_A4;
    }

    // ---- the print screen ----

    /** For the activity PrintManager starts: the document is made, then iOS shows it. Null for a job that is not there. */
    SystemIntents.Request request(Intent dialog) {
        Job found = null;
        synchronized (this) {
            String key = dialog.getData() == null ? "" : dialog.getData().getSchemeSpecificPart();
            for (Job j : jobs.values()) if (key(j.info.getId()).equals(key)) found = j;
        }
        if (found == null) return null;
        final Job job = found;
        SystemIntents.Request r = screen(job);
        r.before = () -> {
            boolean made = write(job);
            if (made) {
                details(r, job);
                return true;
            }
            if (!ended(job)) state(job, job.error != null ? PrintJobInfo.STATE_FAILED : PrintJobInfo.STATE_CANCELED);
            if (job.error != null && !job.error.isEmpty()) {
                new Handler(Looper.getMainLooper()).post(() ->
                        android.widget.Toast.makeText(SystemIntents.app(), job.error, android.widget.Toast.LENGTH_LONG).show());
            }
            Hidden.call(job.adapter, "finish");
            return false;
        };
        return r;
    }

    private SystemIntents.Request screen(Job job) {
        SystemIntents.Request r = new SystemIntents.Request("print");
        if (job.file != null) details(r, job);
        r.answer = a -> {
            if (ended(job)) return null;  // (nothing was shown, or the app has canceled it meanwhile)
            if (a == null || a.length == 0) {
                state(job, PrintJobInfo.STATE_CANCELED);
            } else if (a[0].equals("printed")) {
                state(job, PrintJobInfo.STATE_QUEUED);
                state(job, PrintJobInfo.STATE_STARTED);
                state(job, PrintJobInfo.STATE_COMPLETED);
            } else {
                Log.w(TAG, "not printed: " + a[0]);
                state(job, PrintJobInfo.STATE_FAILED);
            }
            Hidden.call(job.adapter, "finish");
            return null;
        };
        return r;
    }

    private static void details(SystemIntents.Request r, Job job) {
        PrintAttributes a = job.info.getAttributes();
        PrintDocumentInfo d = (PrintDocumentInfo) Hidden.call(job.info, "getDocumentInfo");
        boolean photo = d != null && d.getContentType() == PrintDocumentInfo.CONTENT_TYPE_PHOTO;
        r.arg("file", job.file.getPath()).arg("name", job.info.getLabel())
                .arg("output", a.getColorMode() == PrintAttributes.COLOR_MODE_MONOCHROME ? "gray" : photo ? "photo" : "general")
                .arg("duplex", a.getDuplexMode() == PrintAttributes.DUPLEX_MODE_LONG_EDGE ? "long"
                        : a.getDuplexMode() == PrintAttributes.DUPLEX_MODE_SHORT_EDGE ? "short" : null)
                .arg("landscape", a.getMediaSize().isPortrait() ? null : "1");
    }

    // ---- the document ----

    /** One of the adapter's answers; its methods are the AIDL callbacks' (called on any thread). */
    private static final class Step {
        final CountDownLatch done = new CountDownLatch(1);
        boolean ok;
        CharSequence error;
        PrintDocumentInfo info;
        PageRange[] pages;

        public void onLayoutFinished(PrintDocumentInfo info, boolean changed, int sequence) {
            this.info = info;
            end(true, null);
        }
        public void onLayoutFailed(CharSequence error, int sequence) { end(false, error == null ? "" : error); }
        public void onLayoutCanceled(int sequence) { end(false, null); }
        public void onWriteFinished(PageRange[] pages, int sequence) {
            this.pages = pages;
            end(true, null);
        }
        public void onWriteFailed(CharSequence error, int sequence) { end(false, error == null ? "" : error); }
        public void onWriteCanceled(int sequence) { end(false, null); }
        /** The adapter's activity is gone. */
        public void onDestroy() { end(false, null); }

        private synchronized void end(boolean ok, CharSequence error) {
            if (done.getCount() == 0) return;
            this.ok = ok;
            this.error = error;
            done.countDown();
        }

        boolean await() {
            try {
                if (!done.await(PATIENCE_MIN, TimeUnit.MINUTES)) error = "";
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return ok;
        }
    }

    /** Has the app write the document; off the main thread, which the adapter works on. */
    private boolean write(Job job) {
        PrintAttributes attributes = job.info.getAttributes();
        Hidden.call(job.adapter, "start");
        Step layout = new Step();
        Hidden.call(job.adapter, "setObserver", LocalService.create("android.print.IPrintDocumentAdapterObserver", layout).iface);
        Bundle extras = new Bundle();
        // (Not a preview: what iOS shows is what it prints.)
        extras.putBoolean(PrintDocumentAdapter.EXTRA_PRINT_PREVIEW, false);
        Hidden.call(job.adapter, "layout", new PrintAttributes.Builder().build(), attributes,
                LocalService.create("android.print.ILayoutResultCallback", layout).iface, extras, 1);
        if (!layout.await()) return failed(job, layout, "layout");
        Hidden.call(job.info, "setDocumentInfo", layout.info);
        File dir = SystemIntents.hostDir("andropkg-print");
        dir.mkdirs();
        job.file = new File(dir, key(job.info.getId()).replaceAll("[^0-9A-Za-z-]", "_") + ".pdf");
        Step write = new Step();
        Hidden.call(job.adapter, "setObserver", LocalService.create("android.print.IPrintDocumentAdapterObserver", write).iface);
        try {
            ParcelFileDescriptor to = ParcelFileDescriptor.open(job.file, ParcelFileDescriptor.MODE_READ_WRITE
                    | ParcelFileDescriptor.MODE_CREATE | ParcelFileDescriptor.MODE_TRUNCATE);  // (the adapter's side closes it)
            Hidden.call(job.adapter, "write", new PageRange[] {PageRange.ALL_PAGES}, to,
                    LocalService.create("android.print.IWriteResultCallback", write).iface, 2);
        } catch (java.io.IOException e) {
            Log.w(TAG, "no file for the document", e);
            job.error = "";
            return false;
        }
        if (!write.await()) return failed(job, write, "writing");
        if (job.file.length() == 0) {
            Log.w(TAG, "an empty document");
            job.error = "";
            return false;
        }
        Log.i(TAG, "\"" + job.info.getLabel() + "\": " + job.file.length() + " bytes, "
                + (layout.info == null ? "?" : layout.info.getPageCount()) + " pages for " + attributes.getMediaSize().getId());
        return !ended(job);
    }

    private static boolean failed(Job job, Step step, String what) {
        job.error = step.error == null ? null : step.error.toString();
        Log.w(TAG, what + (step.error == null ? " canceled" : " failed: " + step.error));
        return false;
    }
}
