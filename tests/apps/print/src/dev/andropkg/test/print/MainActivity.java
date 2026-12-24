package dev.andropkg.test.print;

import android.app.Activity;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.IntentSender;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.Shader;
import android.graphics.pdf.PdfDocument;
import android.graphics.pdf.PdfRenderer;
import android.os.Bundle;
import android.os.CancellationSignal;
import android.os.ParcelFileDescriptor;
import android.print.PageRange;
import android.print.PrintAttributes;
import android.print.PrintDocumentAdapter;
import android.print.PrintDocumentInfo;
import android.print.PrintJob;
import android.print.PrintJobInfo;
import android.print.PrintManager;
import android.print.pdf.PrintedPdfDocument;
import android.util.Base64;
import android.util.Log;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.TextView;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

/** PDFs written (PdfDocument) and read (PdfRenderer); documents and web pages printed (PrintManager). */
public class MainActivity extends Activity {
    private static final String TAG = "PrintTest";
    /** One empty page; the password is "p". */
    private static final String LOCKED =
            "JVBERi0xLjYKJcTl8uXrp/Og0MTGCjQgMCBvYmoKPDwgL0xlbmd0aCAzMiAvRmlsdGVyIC9GbGF0ZURlY29kZSA+PgpzdHJlYW0K"
            + "RgLRd048D/8I6RPMR23jGYRPic6lKgoDaqUTOpKRcD8KZW5kc3RyZWFtCmVuZG9iagoxIDAgb2JqCjw8IC9UeXBlIC9QYWdlIC9Q"
            + "YXJlbnQgMiAwIFIgL1Jlc291cmNlcyAzIDAgUiAvQ29udGVudHMgNCAwIFIgPj4KZW5kb2JqCjMgMCBvYmoKPDwgL1Byb2NTZXQg"
            + "WyAvUERGIF0gPj4KZW5kb2JqCjIgMCBvYmoKPDwgL1R5cGUgL1BhZ2VzIC9NZWRpYUJveCBbMCAwIDEwMCAxMDBdIC9Db3VudCAx"
            + "IC9LaWRzIFsgMSAwIFIgXSA+PgplbmRvYmoKNSAwIG9iago8PCAvVHlwZSAvQ2F0YWxvZyAvUGFnZXMgMiAwIFIgL1ZlcnNpb24g"
            + "LzEuNiA+PgplbmRvYmoKNiAwIG9iago8PCAvUHJvZHVjZXIgKFwwMzRcMDI1XDAyMENcMDM11Oml2nlfp7awbvZfS0y4y6yOzES8"
            + "oFwwMjFcMDIyXDAzMuP4kGJcMDM0ky54hNQgK/3QzzZ0YeFwTkinR2K7N41aoIbyXDAxN5Nxod5cXM9rVbtcMDAymtjrXDAxMrDR"
            + "XDAxMykKL0NyZWF0aW9uRGF0ZSAor1wwMTZcMDMzg7LVyVwwMDWbXDAyN1oy3cRcMDIxq3EgiXDVTvJHXCkuJ4dcMDA1Ia6f7saL"
            + "ZWNR0KT0XDAxNlwwMjPf1Kc47SkKL01vZERhdGUgKKTWaMaQXDAzNybYeFwwMjdA99aOL/X/c6ltp3u35Nevwtvkl2tnrujKz5PJ"
            + "oWyBVE7VPnKX3ikgPj4KZW5kb2JqCjcgMCBvYmoKPDwgL0ZpbHRlciAvU3RhbmRhcmQgL1YgNCAvUiA0IC9MZW5ndGggMTI4IC9D"
            + "RiA8PCAvU3RkQ0YgPDwgL0F1dGhFdmVudCAvRG9jT3BlbgovQ0ZNIC9BRVNWMiAvTGVuZ3RoIDE2ID4+ID4+IC9TdG1GIC9TdGRD"
            + "RiAvU3RyRiAvU3RkQ0YgL0VuY3J5cHRNZXRhZGF0YSB0cnVlCi9PIDwyZjJmMGExOTkwMTkyYzYwMTE0NzMwYmRjZDM5ZjM3ODI4"
            + "YTUzYzg5YTM0MGRkNDczYzg1Mjk5ZGM1MjU4ZTFjPiAvVSA8Y2RiMzQzYTE4NzFiNTgzNDc2MTM2ZWNmNGJlMTJiMTQwMDAwMDAw"
            + "MDAwMDAwMDAwMDAwMDAwMDAwMDAwMDAwMD4KL1AgLTQgPj4KZW5kb2JqCnhyZWYKMCA4CjAwMDAwMDAwMDAgNjU1MzUgZiAKMDAw"
            + "MDAwMDEyNSAwMDAwMCBuIAowMDAwMDAwMjQ0IDAwMDAwIG4gCjAwMDAwMDAyMDUgMDAwMDAgbiAKMDAwMDAwMDAyMiAwMDAwMCBu"
            + "IAowMDAwMDAwMzI3IDAwMDAwIG4gCjAwMDAwMDAzOTAgMDAwMDAgbiAKMDAwMDAwMDY5NyAwMDAwMCBuIAp0cmFpbGVyCjw8IC9T"
            + "aXplIDggL1Jvb3QgNSAwIFIgL0VuY3J5cHQgNyAwIFIgL0luZm8gNiAwIFIgL0lEIFsgPGZjN2YwZjlkYzVkZjgwNzMzMzdjMjBi"
            + "ODhjYWJkMjk5Pgo8ZmM3ZjBmOWRjNWRmODA3MzMzN2MyMGI4OGNhYmQyOTk+IF0gPj4Kc3RhcnR4cmVmCjEwMTgKJSVFT0YK";

    interface Step { String run() throws Exception; }
    private final BlockingQueue<String> results = new LinkedBlockingQueue<>();

    private void step(String name, Step s) {
        try {
            Log.i(TAG, "[print] " + name + ": " + s.run());
        } catch (Throwable t) {
            Log.e(TAG, "[print] " + name + ": " + t, t);
        }
    }

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        TextView v = new TextView(this);
        v.setText("Print");
        setContentView(v);
        new Thread(() -> {
            pdf();
            print();
            Log.i(TAG, "[print] done");
            if (Boolean.getBoolean("andropkg.test.autofinish")) runOnUiThread(this::finish);
        }).start();
    }

    private static String hex(Bitmap b, int x, int y) { return Integer.toHexString(b.getPixel(x, y)); }

    private File write(String name, PdfDocument d) throws IOException {
        File f = new File(getFilesDir(), name);
        try (FileOutputStream out = new FileOutputStream(f)) {
            d.writeTo(out);
        }
        d.close();
        return f;
    }

    private static PdfRenderer open(File f) throws IOException {
        return new PdfRenderer(ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY));
    }

    /** The page, white behind it, `w` pixels wide. */
    private static Bitmap render(PdfRenderer r, int page, int w, Rect clip, Matrix m, int mode) {
        try (PdfRenderer.Page p = r.openPage(page)) {
            Bitmap b = Bitmap.createBitmap(w, w * p.getHeight() / p.getWidth(), Bitmap.Config.ARGB_8888);
            b.eraseColor(Color.WHITE);
            p.render(b, clip, m, mode);
            return b;
        }
    }

    private static int dark(Bitmap b, int l, int t, int r, int bottom) {
        int n = 0;
        for (int y = t; y < bottom; y++) for (int x = l; x < r; x++) if (Color.luminance(b.getPixel(x, y)) < .4f) n++;
        return n;
    }

    private void pdf() {
        File file = new File(getFilesDir(), "two.pdf");
        step("written", () -> {
            PdfDocument d = new PdfDocument();
            PdfDocument.Page p = d.startPage(new PdfDocument.PageInfo.Builder(595, 842, 1).create());
            Canvas c = p.getCanvas();
            Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
            paint.setTextSize(40);
            c.drawText("Hello, \u043f\u0435\u0447\u0430\u0442\u044c", 50, 100, paint);
            paint.setColor(Color.RED);
            c.drawRect(100, 200, 200, 300, paint);
            paint.setShader(new LinearGradient(300, 0, 500, 0, Color.BLUE, Color.GREEN, Shader.TileMode.CLAMP));
            c.drawRect(300, 200, 500, 300, paint);
            Bitmap picture = Bitmap.createBitmap(10, 10, Bitmap.Config.ARGB_8888);
            picture.eraseColor(Color.MAGENTA);
            c.drawBitmap(picture, null, new Rect(100, 400, 200, 500), null);
            d.finishPage(p);
            p = d.startPage(new PdfDocument.PageInfo.Builder(400, 300, 2).setContentRect(new Rect(50, 50, 350, 250)).create());
            c = p.getCanvas();
            c.drawColor(Color.YELLOW);
            d.finishPage(p);
            int pages = d.getPages().size();
            write("two.pdf", d);
            byte[] all = Files.readAllBytes(file.toPath());
            return pages + " pages, " + new String(all, 0, 5, StandardCharsets.US_ASCII) + " small="
                    + (all.length > 1000 && all.length < 200000);
        });
        step("read", () -> {
            try (PdfRenderer r = open(file)) {
                String s = r.getPageCount() + " pages";
                for (int i = 0; i < r.getPageCount(); i++) {
                    try (PdfRenderer.Page p = r.openPage(i)) { s += ", " + p.getIndex() + ":" + p.getWidth() + "x" + p.getHeight(); }
                }
                return s + ", scaled=" + r.shouldScaleForPrinting();
            }
        });
        step("shown", () -> {
            try (PdfRenderer r = open(file)) {
                Bitmap b = render(r, 0, 1190, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY);
                Bitmap second = render(r, 1, 400, null, null, PdfRenderer.Page.RENDER_MODE_FOR_PRINT);
                int left = b.getPixel(610, 500), right = b.getPixel(990, 500);
                return "red " + hex(b, 300, 500) + " magenta " + hex(b, 300, 900) + " white " + hex(b, 20, 20) + " gradient "
                        + (Color.blue(left) > 230 && Color.green(right) > 230) + " text " + (dark(b, 100, 130, 700, 210) > 1000)
                        + " below " + dark(b, 100, 240, 700, 380) + "; second " + hex(second, 200, 150) + " " + hex(second, 20, 20)
                        + " " + hex(second, 340, 240);
            }
        });
        step("placed", () -> {
            try (PdfRenderer r = open(file)) {
                Matrix m = new Matrix();
                m.setTranslate(-100, -200);  // the red square's corner in the bitmap's
                Bitmap moved = render(r, 0, 200, null, m, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY);
                Bitmap clipped = render(r, 1, 400, new Rect(0, 0, 200, 150), null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY);
                Matrix turn = new Matrix();
                turn.setRotate(90);
                turn.postTranslate(300, 0);  // (400 x 300 as 300 x 400)
                Bitmap turned = Bitmap.createBitmap(300, 400, Bitmap.Config.ARGB_8888);
                try (PdfRenderer.Page p = r.openPage(1)) { p.render(turned, null, turn, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY); }
                return hex(moved, 1, 1) + " " + hex(moved, 98, 98) + " " + hex(moved, 105, 105) + "; "
                        + hex(clipped, 100, 70) + " " + hex(clipped, 190, 140) + "; " + hex(turned, 150, 200) + " " + hex(turned, 20, 20);
            }
        });
        step("turned page", () -> {
            // 200 x 100 with a crop box, shown turned: the red corner is at the bottom left, so after 90 degrees at the top left.
            String content = "1 0 0 rg 20 10 40 40 re f";
            StringBuilder s = new StringBuilder("%PDF-1.4\n");
            String[] objects = {"<</Type/Catalog/Pages 2 0 R/ViewerPreferences<</PrintScaling/None>>>>",
                    "<</Type/Pages/Kids[3 0 R]/Count 1>>",
                    "<</Type/Page/Parent 2 0 R/MediaBox[0 0 200 100]/CropBox[20 10 180 90]/Rotate 90/Contents 4 0 R/Resources<<>>>>",
                    "<</Length " + content.length() + ">>stream\n" + content + "\nendstream"};
            int[] at = new int[objects.length];
            for (int i = 0; i < objects.length; i++) {
                at[i] = s.length();
                s.append(i + 1).append(" 0 obj").append(objects[i]).append("endobj\n");
            }
            int xref = s.length();
            s.append("xref\n0 5\n0000000000 65535 f \n");
            for (int a : at) s.append(String.format(java.util.Locale.ROOT, "%010d 00000 n \n", a));
            s.append("trailer<</Size 5/Root 1 0 R>>\nstartxref\n").append(xref).append("\n%%EOF");
            File f = new File(getFilesDir(), "turned.pdf");
            Files.write(f.toPath(), s.toString().getBytes(StandardCharsets.US_ASCII));
            try (PdfRenderer r = open(f); PdfRenderer.Page p = r.openPage(0)) {
                Bitmap b = Bitmap.createBitmap(p.getWidth(), p.getHeight(), Bitmap.Config.ARGB_8888);
                p.render(b, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY);
                return p.getWidth() + "x" + p.getHeight() + " " + hex(b, 2, 2) + " " + hex(b, 38, 38) + " " + hex(b, 45, 45)
                        + " scaled=" + r.shouldScaleForPrinting();
            }
        });
        step("not a PDF", () -> {
            File f = new File(getFilesDir(), "text.pdf");
            Files.write(f.toPath(), "text".getBytes(StandardCharsets.US_ASCII));
            try (PdfRenderer r = open(f)) {
                return "opened";
            } catch (IOException e) {
                return "IOException";
            }
        });
        step("locked", () -> {
            File f = new File(getFilesDir(), "locked.pdf");
            Files.write(f.toPath(), Base64.decode(LOCKED, 0));
            try (PdfRenderer r = open(f)) {
                return "opened";
            } catch (SecurityException e) {
                return "SecurityException";
            }
        });
    }

    // ---- printing ----

    /** Two pages in the way of Android's guide (PrintedPdfDocument). */
    private final class Report extends PrintDocumentAdapter {
        private final String fails;
        private PrintedPdfDocument document;

        Report(String fails) { this.fails = fails; }

        @Override public void onStart() { results.add("start"); }

        @Override public void onLayout(PrintAttributes before, PrintAttributes now, CancellationSignal cancel,
                LayoutResultCallback callback, Bundle extras) {
            PrintAttributes.MediaSize m = now.getMediaSize();
            results.add("layout " + m.getWidthMils() + "x" + m.getHeightMils() + " " + now.getResolution().getHorizontalDpi() + "dpi "
                    + now.getMinMargins().getLeftMils() + " color " + now.getColorMode() + " preview "
                    + extras.getBoolean(EXTRA_PRINT_PREVIEW));
            if ("layout".equals(fails)) {
                callback.onLayoutFailed("no layout");
                return;
            }
            document = new PrintedPdfDocument(MainActivity.this, now);
            callback.onLayoutFinished(new PrintDocumentInfo.Builder("report.pdf")
                    .setContentType(PrintDocumentInfo.CONTENT_TYPE_DOCUMENT).setPageCount(2).build(), true);
        }

        @Override public void onWrite(PageRange[] pages, ParcelFileDescriptor to, CancellationSignal cancel, WriteResultCallback callback) {
            for (int i = 0; i < 2; i++) {
                PdfDocument.Page p = document.startPage(i);
                p.getCanvas().drawColor(i == 0 ? Color.CYAN : Color.GREEN);
                document.finishPage(p);
            }
            try (FileOutputStream out = new FileOutputStream(to.getFileDescriptor())) {
                document.writeTo(out);
            } catch (IOException e) {
                callback.onWriteFailed(e.toString());
                return;
            } finally {
                document.close();
            }
            results.add("write " + pages[0].equals(PageRange.ALL_PAGES));
            callback.onWriteFinished(pages);
        }

        @Override public void onFinish() { results.add("finish"); }
    }

    private String all(int seconds) throws InterruptedException {
        StringBuilder s = new StringBuilder();
        for (String r; (r = results.poll(seconds, TimeUnit.SECONDS)) != null; ) {
            s.append(s.length() == 0 ? "" : "; ").append(r);
            if (r.equals("finish")) break;
        }
        return s.toString();
    }

    private PrintJob start(String name, PrintDocumentAdapter adapter, PrintAttributes attributes) throws Exception {
        PrintJob[] job = new PrintJob[1];
        CountDownLatch started = new CountDownLatch(1);
        runOnUiThread(() -> {
            job[0] = getSystemService(PrintManager.class).print(name, adapter, attributes);
            started.countDown();
        });
        started.await();
        return job[0];
    }

    private void print() {
        step("feature", () -> getPackageManager().hasSystemFeature("android.software.print") + " "
                + (((Context) this).getSystemService(PRINT_SERVICE) != null));
        PrintJob[] first = new PrintJob[1];
        step("printed", () -> {
            first[0] = start("Report", new Report(null), new PrintAttributes.Builder()
                    .setMediaSize(PrintAttributes.MediaSize.ISO_A5.asLandscape()).setColorMode(PrintAttributes.COLOR_MODE_MONOCHROME).build());
            String created = (first[0].getInfo().getState() == PrintJobInfo.STATE_CREATED) + " " + first[0].getInfo().getLabel();
            return created + "; " + all(120) + "; completed=" + first[0].isCompleted();
        });
        step("canceled", () -> {
            PrintJob job = start("Second", new Report(null), null);
            return all(120) + "; canceled=" + job.isCancelled();
        });
        step("failed", () -> {
            PrintJob job = start("Third", new Report("layout"), null);
            return all(120) + "; failed=" + job.isFailed() + "; jobs " + getSystemService(PrintManager.class).getPrintJobs().size()
                    + " same=" + first[0].equals(getSystemService(PrintManager.class).getPrintJobs().get(0));
        });
        step("web page", () -> {
            WebView[] web = new WebView[1];
            CountDownLatch loaded = new CountDownLatch(1);
            runOnUiThread(() -> {
                web[0] = new WebView(this);
                web[0].setWebViewClient(new WebViewClient() {
                    @Override public void onPageFinished(WebView view, String url) { loaded.countDown(); }
                });
                web[0].layout(0, 0, 800, 1200);
                web[0].loadDataWithBaseURL(null, "<style>body{margin:0;-webkit-print-color-adjust:exact}</style>"
                        + "<div style='background:#00f;height:5000px;-webkit-print-color-adjust:exact'>.</div>", "text/html", "utf-8", null);
            });
            if (!loaded.await(20, TimeUnit.SECONDS)) return "not loaded";
            PrintDocumentAdapter[] adapter = new PrintDocumentAdapter[1];
            CountDownLatch made = new CountDownLatch(1);
            runOnUiThread(() -> {
                adapter[0] = web[0].createPrintDocumentAdapter("page");
                made.countDown();
            });
            made.await();
            File f = new File(getFilesDir(), "web.pdf");
            PrintJob job = start("Page", new Copying(adapter[0], f), null);
            String s = all(120);
            try (PdfRenderer r = open(f)) {
                PdfRenderer.Page p = r.openPage(0);
                int w = p.getWidth(), h = p.getHeight();
                p.close();
                Bitmap b = render(r, 0, w, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY);
                return s + "; " + w + "x" + h + " more=" + (r.getPageCount() > 1) + " blue="
                        + (Color.blue(b.getPixel(40, h / 2)) > 200 && Color.red(b.getPixel(40, h / 2)) < 60) + " margin " + hex(b, 5, 5)
                        + "; completed=" + job.isCompleted();
            }
        });
        step("sender", () -> {
            Intent i = new Intent(this, AnswerActivity.class);
            IntentSender sender = PendingIntent.getActivity(this, 0, i, PendingIntent.FLAG_IMMUTABLE).getIntentSender();
            runOnUiThread(() -> {
                try {
                    startIntentSenderForResult(sender, 5, null, 0, 0, 0);
                } catch (IntentSender.SendIntentException e) {
                    results.add(e.toString());
                }
            });
            return results.poll(20, TimeUnit.SECONDS);
        });
    }

    /** Keeps what the web page's adapter writes, as apps do that make PDFs of pages. */
    private final class Copying extends PrintDocumentAdapter {
        private final PrintDocumentAdapter to;
        private final File copy;
        private ParcelFileDescriptor written;

        Copying(PrintDocumentAdapter to, File copy) {
            this.to = to;
            this.copy = copy;
        }
        @Override public void onStart() { to.onStart(); }
        @Override public void onLayout(PrintAttributes before, PrintAttributes now, CancellationSignal cancel,
                LayoutResultCallback callback, Bundle extras) { to.onLayout(before, now, cancel, callback, extras); }
        @Override public void onWrite(PageRange[] pages, ParcelFileDescriptor fd, CancellationSignal cancel, WriteResultCallback callback) {
            try {
                written = fd.dup();
            } catch (IOException e) {
                results.add(e.toString());
            }
            to.onWrite(pages, fd, cancel, callback);
        }
        @Override public void onFinish() {
            to.onFinish();
            try (ParcelFileDescriptor.AutoCloseInputStream in = new ParcelFileDescriptor.AutoCloseInputStream(written)) {
                in.getChannel().position(0);
                Files.copy(in, copy.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            } catch (IOException | RuntimeException e) {
                results.add(e.toString());
            }
            results.add("finish");
        }
    }

    @Override protected void onActivityResult(int request, int result, Intent data) {
        results.add("result " + request + " " + result + " " + (data == null ? null : data.getStringExtra("answer")));
    }
}
