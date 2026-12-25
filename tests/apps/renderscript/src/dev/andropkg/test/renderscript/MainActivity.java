package dev.andropkg.test.renderscript;

import android.app.Activity;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ImageFormat;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.media.Image;
import android.media.ImageReader;
import android.os.Bundle;
import android.os.SystemClock;
import android.renderscript.Allocation;
import android.renderscript.Element;
import android.renderscript.FieldPacker;
import android.renderscript.Float4;
import android.renderscript.Int4;
import android.renderscript.Matrix3f;
import android.renderscript.Matrix4f;
import android.renderscript.RenderScript;
import android.renderscript.Sampler;
import android.renderscript.Script;
import android.renderscript.ScriptC;
import android.renderscript.ScriptGroup;
import android.renderscript.ScriptIntrinsic3DLUT;
import android.renderscript.ScriptIntrinsicBlend;
import android.renderscript.ScriptIntrinsicBlur;
import android.renderscript.ScriptIntrinsicColorMatrix;
import android.renderscript.ScriptIntrinsicConvolve3x3;
import android.renderscript.ScriptIntrinsicConvolve5x5;
import android.renderscript.ScriptIntrinsicHistogram;
import android.renderscript.ScriptIntrinsicLUT;
import android.renderscript.ScriptIntrinsicResize;
import android.renderscript.ScriptIntrinsicYuvToRGB;
import android.renderscript.Type;
import android.util.Log;
import android.widget.ImageView;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

/** RenderScript's own kernels against what they are defined to compute, and the memory they work on. */
@SuppressWarnings("deprecation")
public class MainActivity extends Activity {
    private static final String TAG = "RenderScriptTest";
    private RenderScript rs;
    private ImageView view;

    private interface Step { String run() throws Exception; }

    private void step(String name, Step s) {
        String line;
        try {
            line = s.run();
        } catch (Throwable t) {
            Log.w(TAG, name, t);
            line = t.toString();
        }
        Log.i(TAG, "[renderscript] " + name + ": " + line);
    }

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        view = new ImageView(this);
        setContentView(view);
        new Thread(this::run, "test").start();
    }

    /** A picture with some of everything, not opaque everywhere. */
    private static Bitmap picture(int w, int h) {
        Bitmap b = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(b);
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        p.setColor(Color.rgb(20, 90, 200));
        c.drawRect(w / 8f, h / 8f, w * 0.7f, h * 0.8f, p);
        p.setColor(Color.rgb(250, 140, 10));
        c.drawCircle(w * 0.6f, h * 0.5f, h * 0.3f, p);
        p.setColor(Color.WHITE);
        c.drawRect(0, h * 0.45f, w, h * 0.5f, p);
        return b;
    }

    private static int[][] components(Bitmap b) {
        ByteBuffer all = ByteBuffer.allocate(b.getByteCount());
        b.copyPixelsToBuffer(all);
        int[][] c = new int[4][b.getWidth() * b.getHeight()];
        for (int i = 0; i < all.capacity(); i++) c[i % 4][i / 4] = all.get(i) & 0xff;
        return c;
    }

    /** The largest difference between a picture and `kernel`, a square of odd size, over another one. */
    private static int off(Bitmap from, Bitmap got, double[][] kernel) {
        int w = from.getWidth(), h = from.getHeight(), around = kernel.length / 2, worst = 0;
        int[][] in = components(from), out = components(got);
        for (int c = 0; c < 4; c++) {
            for (int y = 0; y < h; y++) {
                for (int x = 0; x < w; x++) {
                    double sum = 0;
                    for (int j = -around; j <= around; j++) {
                        for (int i = -around; i <= around; i++) {
                            int at = Math.max(0, Math.min(h - 1, y + j)) * w + Math.max(0, Math.min(w - 1, x + i));
                            sum += in[c][at] * kernel[j + around][i + around];
                        }
                    }
                    int want = (int) Math.round(Math.max(0, Math.min(255, sum)));
                    worst = Math.max(worst, Math.abs(want - out[c][y * w + x]));
                }
            }
        }
        return worst;
    }

    private static double[][] gauss(float radius) {
        double sigma = 0.4 * radius + 0.6, all = 0;
        int around = (int) Math.ceil(radius);
        double[][] k = new double[2 * around + 1][2 * around + 1];
        for (int j = -around; j <= around; j++) {
            for (int i = -around; i <= around; i++) {
                all += k[j + around][i + around] = Math.exp(-(i * i + j * j) / (2 * sigma * sigma));
            }
        }
        for (double[] row : k) for (int i = 0; i < row.length; i++) row[i] /= all;
        return k;
    }

    private Bitmap blurred(Bitmap from, float radius) {
        Bitmap out = Bitmap.createBitmap(from.getWidth(), from.getHeight(), Bitmap.Config.ARGB_8888);
        Allocation in = Allocation.createFromBitmap(rs, from), to = Allocation.createFromBitmap(rs, out);
        ScriptIntrinsicBlur blur = ScriptIntrinsicBlur.create(rs, Element.U8_4(rs));
        blur.setRadius(radius);
        blur.setInput(in);
        blur.forEach(to);
        to.copyTo(out);
        in.destroy();
        to.destroy();
        blur.destroy();
        return out;
    }

    private static String hex(Bitmap b, int x, int y) { return Integer.toHexString(b.getPixel(x, y)); }

    private Allocation colors(int... rgba) {
        byte[] bytes = new byte[rgba.length * 4];
        ByteBuffer.wrap(bytes).asIntBuffer().put(rgba);
        Allocation a = Allocation.createSized(rs, Element.U8_4(rs), rgba.length);
        a.copyFrom(bytes);
        return a;
    }

    private static String colors(Allocation a) {
        byte[] bytes = new byte[a.getBytesSize()];
        a.copyTo(bytes);
        StringBuilder s = new StringBuilder();
        for (int i = 0; i < bytes.length; i += 4) {
            s.append(i == 0 ? "" : " ").append(String.format("%08x", ByteBuffer.wrap(bytes).getInt(i)));
        }
        return s.toString();
    }

    private void run() {
        step("create", () -> {
            rs = RenderScript.create(this);
            return (rs != null) + " same " + (RenderScript.create(this) == rs);
        });
        Bitmap small = picture(90, 60);
        step("blur", () -> {
            StringBuilder s = new StringBuilder("off by");
            for (float r : new float[] {0.5f, 1, 4.5f, 12, 25}) s.append(' ').append(off(small, blurred(small, r), gauss(r)));
            // One component, a part of the picture, into itself.
            byte[] line = new byte[100];
            line[50] = (byte) 200;
            Type t = new Type.Builder(rs, Element.U8(rs)).setX(100).setY(1).create();
            Allocation a = Allocation.createTyped(rs, t);
            a.copyFrom(line);
            ScriptIntrinsicBlur blur = ScriptIntrinsicBlur.create(rs, Element.U8(rs));
            blur.setRadius(1);
            blur.setInput(a);
            blur.forEach(a, new Script.LaunchOptions().setX(50, 60));
            a.copyTo(line);
            return s + ", in place " + Arrays.toString(Arrays.copyOfRange(line, 48, 53));
        });
        step("speed", () -> {
            Bitmap big = picture(1080, 2400);
            blurred(big, 5);
            long start = SystemClock.elapsedRealtimeNanos();
            Bitmap b = blurred(big, 25);
            long ms = (SystemClock.elapsedRealtimeNanos() - start) / 1000000;
            runOnUiThread(() -> view.setImageBitmap(b));
            return "a screen, radius 25: " + ms + " ms, fast " + (ms < 400);
        });
        step("matrix", () -> {
            ScriptIntrinsicColorMatrix m = ScriptIntrinsicColorMatrix.create(rs);
            Allocation in = colors(0xff000080, 0x00ff00ff, 0x102030ff), out = colors(0, 0, 0);
            m.forEach(in, out);
            String s = colors(out);
            m.setGreyscale();
            m.forEach(in, out);
            s += ", grey " + colors(out);
            m.setColorMatrix(new Matrix4f(new float[] {-1, 0, 0, 0, 0, -1, 0, 0, 0, 0, -1, 0, 0, 0, 0, 1}));
            m.setAdd(1, 1, 1, 0);
            m.forEach(in, out);
            s += ", negative " + colors(out);
            Allocation f = Allocation.createSized(rs, Element.F32_4(rs), 3);
            m.setColorMatrix(new Matrix3f());
            m.setAdd(0, 0, 0, 0.5f);
            m.forEach(in, f);
            float[] v = new float[12];
            f.copyTo(v);
            return s + ", floats " + v[0] + " " + v[3] + " " + v[5] + " " + v[11];
        });
        step("convolve", () -> {
            Allocation in = Allocation.createFromBitmap(rs, small);
            Bitmap b = Bitmap.createBitmap(90, 60, Bitmap.Config.ARGB_8888);
            Allocation out = Allocation.createTyped(rs, in.getType());
            ScriptIntrinsicConvolve3x3 c = ScriptIntrinsicConvolve3x3.create(rs, Element.U8_4(rs));
            c.setInput(in);
            c.forEach(out);
            out.copyTo(b);
            int same = off(small, b, new double[][] {{1}});
            c.setCoefficients(new float[] {0, -1, 0, -1, 5, -1, 0, -1, 0});
            c.forEach(out);
            out.copyTo(b);
            int sharp = off(small, b, new double[][] {{0, -1, 0}, {-1, 5, -1}, {0, -1, 0}});
            float[] f = new float[25];
            double[][] k = new double[5][5];
            for (int i = 0; i < 25; i++) k[i / 5][i % 5] = f[i] = (i % 7 - 2) / 32f;
            ScriptIntrinsicConvolve5x5 c5 = ScriptIntrinsicConvolve5x5.create(rs, Element.U8_4(rs));
            c5.setInput(in);
            c5.setCoefficients(f);
            c5.forEach(out);
            out.copyTo(b);
            return "off by " + same + " " + sharp + " " + off(small, b, k);
        });
        step("blend", () -> {
            ScriptIntrinsicBlend blend = ScriptIntrinsicBlend.create(rs, Element.U8_4(rs));
            Allocation from = colors(0x80000080, 0x204060ff);
            StringBuilder s = new StringBuilder();
            for (int mode = 0; mode < 14; mode++) {
                Allocation to = colors(0x00ff00ff, 0x40400080);
                switch (mode) {
                    case 0: blend.forEachClear(from, to); break;
                    case 1: blend.forEachSrc(from, to); break;
                    case 2: blend.forEachDst(from, to); break;
                    case 3: blend.forEachSrcOver(from, to); break;
                    case 4: blend.forEachDstOver(from, to); break;
                    case 5: blend.forEachSrcIn(from, to); break;
                    case 6: blend.forEachDstIn(from, to); break;
                    case 7: blend.forEachSrcOut(from, to); break;
                    case 8: blend.forEachDstOut(from, to); break;
                    case 9: blend.forEachSrcAtop(from, to); break;
                    case 10: blend.forEachDstAtop(from, to); break;
                    case 11: blend.forEachXor(from, to); break;
                    case 12: blend.forEachMultiply(from, to); break;
                    default: blend.forEachAdd(from, to); blend.forEachSubtract(from, to); break;
                }
                s.append(mode == 0 ? "" : ", ").append(colors(to));
            }
            return s.toString();
        });
        step("tables", () -> {
            ScriptIntrinsicLUT lut = ScriptIntrinsicLUT.create(rs, Element.U8_4(rs));
            for (int i = 0; i < 256; i++) lut.setRed(i, 255 - i);
            lut.setAlpha(255, 7);
            Allocation in = colors(0x102030ff, 0xff000001), out = colors(0, 0);
            lut.forEach(in, out);
            String s = colors(out);
            // A cube that swaps red and blue, of 3x3x3 colors: between them it is interpolated.
            Type cube = new Type.Builder(rs, Element.U8_4(rs)).setX(3).setY(3).setZ(3).create();
            byte[] c = new byte[27 * 4];
            for (int i = 0; i < 27; i++) {
                c[i * 4] = (byte) (i / 9 * 255 / 2);
                c[i * 4 + 1] = (byte) (i / 3 % 3 * 255 / 2);
                c[i * 4 + 2] = (byte) (i % 3 * 255 / 2);
            }
            Allocation colors = Allocation.createTyped(rs, cube);
            colors.copyFrom(c);
            ScriptIntrinsic3DLUT l3 = ScriptIntrinsic3DLUT.create(rs, Element.U8_4(rs));
            l3.setLUT(colors);
            l3.forEach(in, out);
            return s + ", cube " + colors(out);
        });
        step("histogram", () -> {
            Allocation in = colors(0x102030ff, 0x10ff30ff, 0x112130ff);
            Allocation counts = Allocation.createSized(rs, Element.I32_4(rs), 256);
            ScriptIntrinsicHistogram h = ScriptIntrinsicHistogram.create(rs, Element.U8_4(rs));
            h.setOutput(counts);
            h.forEach(in);
            int[] n = new int[1024];
            counts.copyTo(n);
            String s = n[0x10 * 4] + " " + n[0x11 * 4] + " " + n[0x20 * 4 + 1] + " " + n[0x30 * 4 + 2] + " " + n[1023];
            Allocation one = Allocation.createSized(rs, Element.I32(rs), 256);
            h.setOutput(one);
            h.setDotCoefficients(1, 0, 0, 0);
            h.forEach_Dot(in);
            int[] m = new int[256];
            one.copyTo(m);
            return s + ", red " + m[0x10] + " " + m[0x11];
        });
        step("resize", () -> {
            Type t = new Type.Builder(rs, Element.RGBA_8888(rs)).setX(180).setY(120).create();
            ScriptIntrinsicResize r = ScriptIntrinsicResize.create(rs);
            r.setInput(Allocation.createFromBitmap(rs, small));
            Allocation out = Allocation.createTyped(rs, t);
            r.forEach_bicubic(out);
            Bitmap b = Bitmap.createBitmap(180, 120, Bitmap.Config.ARGB_8888);
            out.copyTo(b);
            // A slope stays one: 0 40 80 120 at twice the size.
            Allocation line = Allocation.createTyped(rs, new Type.Builder(rs, Element.F32(rs)).setX(4).setY(1).create());
            line.copyFrom(new float[] {0, 40, 80, 120});
            r.setInput(line);
            Allocation wide = Allocation.createTyped(rs, new Type.Builder(rs, Element.F32(rs)).setX(8).setY(1).create());
            r.forEach_bicubic(wide);
            float[] f = new float[8];
            wide.copyTo(f);
            return hex(b, 30, 20) + " " + hex(small, 15, 10) + " " + hex(b, 2, 2) + ", slope " + f[3] + " " + f[4];
        });
        step("yuv", () -> {
            int w = 34, h = 6;
            byte[] nv21 = new byte[w * h * 3 / 2], yv12 = new byte[w * h * 3 / 2];
            Arrays.fill(nv21, 0, w * h, (byte) 120);
            Arrays.fill(yv12, 0, w * h, (byte) 120);
            for (int i = 0; i < w * h / 4; i++) {
                int u = 90 + i, v = 200 - i;
                nv21[w * h + i * 2] = yv12[w * h + i] = (byte) v;
                nv21[w * h + i * 2 + 1] = yv12[w * h * 5 / 4 + i] = (byte) u;
            }
            ScriptIntrinsicYuvToRGB yuv = ScriptIntrinsicYuvToRGB.create(rs, Element.U8_4(rs));
            Type rgba = new Type.Builder(rs, Element.RGBA_8888(rs)).setX(w).setY(h).create();
            String[] got = new String[3];
            for (int i = 0; i < 3; i++) {
                Type.Builder t = new Type.Builder(rs, i == 0 ? Element.U8(rs) : Element.YUV(rs));
                if (i == 0) t.setX(nv21.length);
                else t.setX(w).setY(h).setYuvFormat(i == 1 ? ImageFormat.NV21 : ImageFormat.YV12);
                Allocation in = Allocation.createTyped(rs, t.create()), out = Allocation.createTyped(rs, rgba);
                in.copyFrom(i == 2 ? yv12 : nv21);
                yuv.setInput(in);
                yuv.forEach(out);
                byte[] all = new byte[w * h * 4];
                out.copyTo(all);
                got[i] = Arrays.toString(all);
                if (i == 0) {
                    Bitmap b = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
                    out.copyTo(b);
                    got[i] = got[i] + "|" + hex(b, 0, 0) + " " + hex(b, 33, 5);
                }
            }
            int at = got[0].indexOf('|');
            return got[0].substring(at + 1) + " same " + got[0].substring(0, at).equals(got[1]) + got[1].equals(got[2]);
        });
        step("groups", () -> {
            // Blurred, then grey: one after the other, and as a group of each kind.
            Allocation in = Allocation.createFromBitmap(rs, small), out = Allocation.createTyped(rs, in.getType());
            Bitmap one = blurred(small, 6), b = Bitmap.createBitmap(90, 60, Bitmap.Config.ARGB_8888);
            ScriptIntrinsicBlur blur = ScriptIntrinsicBlur.create(rs, Element.U8_4(rs));
            blur.setRadius(6);
            ScriptIntrinsicColorMatrix grey = ScriptIntrinsicColorMatrix.create(rs);
            grey.setGreyscale();
            grey.forEach(Allocation.createFromBitmap(rs, one), out);
            byte[] want = new byte[90 * 60 * 4], got = new byte[want.length];
            out.copyTo(want);
            // (The first kernel takes its input from a variable, so that is set before.)
            ScriptGroup.Builder builder = new ScriptGroup.Builder(rs);
            builder.addKernel(grey.getKernelID());
            builder.addKernel(blur.getKernelID());
            builder.addConnection(in.getType(), blur.getKernelID(), grey.getKernelID());
            ScriptGroup group = builder.create();
            blur.setInput(in);
            Allocation to = Allocation.createTyped(rs, in.getType());
            group.setOutput(grey.getKernelID(), to);
            group.execute();
            to.copyTo(got);
            String s = "" + Arrays.equals(want, got);
            // The other way round, into a variable.
            grey.forEach(in, to);
            blur.setInput(to);
            blur.forEach(out);
            out.copyTo(want);
            builder = new ScriptGroup.Builder(rs);
            builder.addKernel(blur.getKernelID());
            builder.addKernel(grey.getKernelID());
            builder.addConnection(in.getType(), grey.getKernelID(), blur.getFieldID_Input());
            group = builder.create();
            group.setInput(grey.getKernelID(), in);
            Allocation last = Allocation.createTyped(rs, in.getType());
            group.setOutput(blur.getKernelID(), last);
            group.execute();
            last.copyTo(got);
            s += " " + Arrays.equals(want, got);
            ScriptGroup.Builder2 two = new ScriptGroup.Builder2(rs);
            ScriptGroup.Input unbound = two.addInput();
            ScriptGroup.Closure first = two.addKernel(grey.getKernelID(), in.getType(), unbound);
            ScriptGroup.Closure second = two.addKernel(blur.getKernelID(), in.getType(),
                    new ScriptGroup.Binding(blur.getFieldID_Input(), first.getReturn()));
            ScriptGroup g2 = two.create("greyblur", second.getReturn());
            Object[] results = g2.execute(in);
            ((Allocation) results[0]).copyTo(got);
            return s + " " + Arrays.equals(want, got) + " " + results.length;
        });
        step("memory", () -> {
            Element e = new Element.Builder(rs).add(Element.F32(rs), "weight").add(Element.I32_4(rs), "place")
                    .add(Element.U8_4(rs), "color", 2).create();
            StringBuilder s = new StringBuilder(e.getBytesSize() + " " + e.getSubElementCount() + " " + e.getSubElementName(2)
                    + e.getSubElementArraySize(2) + " at " + e.getSubElementOffsetBytes(2));
            Allocation a = Allocation.createSized(rs, e, 3);
            FieldPacker p = new FieldPacker(16);
            p.addI32(new Int4(5, 6, 7, 8));
            a.setFromFieldPacker(1, 1, p);
            FieldPacker all = new FieldPacker(28);
            all.addF32(0.25f);
            all.addI32(new Int4(1, 2, 3, 4));
            all.addI32(-1);
            all.addI32(-2);
            a.setFromFieldPacker(2, all);
            ByteBuffer raw = a.getByteBuffer().order(java.nio.ByteOrder.nativeOrder());
            s.append(", cells ").append(raw.getInt(28 + 8)).append(' ').append(raw.getFloat(56)).append(' ').append(raw.getInt(80));
            // Threes take the room of fours, unless the app has them without.
            Allocation v = Allocation.createSized(rs, Element.F32_3(rs), 2);
            v.copyFrom(new float[] {1, 2, 3, 0, 4, 5, 6, 0});
            v.setAutoPadding(true);
            float[] tight = new float[6];
            v.copyTo(tight);
            s.append(", threes ").append(Arrays.toString(tight));
            v.copy1DRangeFrom(1, 1, new float[] {7, 8, 9});
            v.setAutoPadding(false);
            float[] wide = new float[8];
            v.copyTo(wide);
            s.append(' ').append(wide[4]).append(' ').append(wide[6]);
            // Parts of rows and of layers, and from one allocation to the other.
            Type t = new Type.Builder(rs, Element.I16(rs)).setX(5).setY(4).setZ(3).create();
            Allocation box = Allocation.createTyped(rs, t), other = Allocation.createTyped(rs, t);
            box.copy3DRangeFrom(1, 1, 1, 2, 2, 2, new short[] {1, 2, 3, 4, 5, 6, 7, 8});
            other.copy3DRangeFrom(0, 0, 0, 3, 3, 2, box, 1, 1, 1);
            short[] cells = new short[60];
            other.copyTo(cells);
            s.append(", box ").append(cells[0]).append(cells[1]).append(cells[5]).append(cells[20]).append(cells[26]).append(cells[2]);
            Allocation flat = Allocation.createTyped(rs, new Type.Builder(rs, Element.U8(rs)).setX(7).setY(3).create());
            flat.copy2DRangeFrom(2, 1, 3, 2, new byte[] {1, 2, 3, 4, 5, 6});
            byte[] part = new byte[4];
            flat.copy2DRangeTo(3, 1, 2, 2, part);
            s.append(", part ").append(Arrays.toString(part));
            try {
                flat.copy2DRangeFrom(5, 1, 3, 2, new byte[6]);
                s.append(" WRONG");
            } catch (RuntimeException x) {
                s.append(' ').append(x.getClass().getSimpleName());
            }
            Bitmap grey = Bitmap.createBitmap(6, 6, Bitmap.Config.ALPHA_8);
            grey.eraseColor(0x80000000);
            Allocation m = Allocation.createFromBitmap(rs, grey, Allocation.MipmapControl.MIPMAP_FULL, Allocation.USAGE_SCRIPT);
            s.append(", levels ").append(m.getType().hasMipmaps()).append(' ').append(m.getType().getCount());
            Sampler c = Sampler.CLAMP_LINEAR(rs);
            return s + ", sampler " + c.getMinification() + " " + Element.RGB_565(rs).getBytesSize() + " " + v.getName();
        });
        step("bitmap", () -> {
            // A bitmap's allocation is the bitmap: what a kernel writes is on the screen without a copy.
            Bitmap b = Bitmap.createBitmap(3, 1, Bitmap.Config.ARGB_8888);
            Allocation a = Allocation.createFromBitmap(rs, b);
            ScriptIntrinsicBlend.create(rs, Element.U8_4(rs)).forEachSrc(colorsIn(b, 0xff8000ff), a);
            a.syncAll(Allocation.USAGE_SHARED);
            Bitmap copy = Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888);
            new Canvas(copy).drawBitmap(b, 0, 0, null);
            Bitmap rgb = Bitmap.createBitmap(2, 2, Bitmap.Config.RGB_565);
            rgb.eraseColor(Color.GREEN);
            Bitmap again = Bitmap.createBitmap(2, 2, Bitmap.Config.RGB_565);
            Allocation.createFromBitmap(rs, rgb).copyTo(again);
            return hex(b, 2, 0) + " " + hex(copy, 0, 0) + ", 565 " + hex(again, 1, 1);
        });
        step("surface", () -> {
            ImageReader reader = ImageReader.newInstance(20, 10, PixelFormat.RGBA_8888, 2);
            Type t = new Type.Builder(rs, Element.RGBA_8888(rs)).setX(20).setY(10).create();
            Allocation a = Allocation.createTyped(rs, t, Allocation.USAGE_IO_OUTPUT | Allocation.USAGE_SCRIPT);
            a.setSurface(reader.getSurface());
            byte[] all = new byte[800];
            for (int i = 0; i < 800; i++) all[i] = (byte) (i / 4);
            a.copyFrom(all);
            a.ioSend();
            for (int i = 0; i < 100; i++) {
                try (Image image = reader.acquireLatestImage()) {
                    if (image == null) {
                        Thread.sleep(20);
                        continue;
                    }
                    Image.Plane p = image.getPlanes()[0];
                    return "pixel 7,3 is " + p.getBuffer().get(3 * p.getRowStride() + 7 * 4);
                }
            }
            return "nothing came";
        });
        step("messages", () -> {
            BlockingQueue<String> said = new LinkedBlockingQueue<>();
            rs.setMessageHandler(new RenderScript.RSMessageHandler() {
                @Override public void run() { said.add(mID + ":" + mLength + ":" + mData[1]); }
            });
            rs.sendMessage(7, new int[] {1, 22, 3});
            rs.setErrorHandler(new RenderScript.RSErrorHandler() {
                @Override public void run() { said.add("error " + mErrorNum + " " + mErrorMessage); }
            });
            ScriptIntrinsicBlur blur = ScriptIntrinsicBlur.create(rs, Element.U8_4(rs));
            blur.forEach(Allocation.createFromBitmap(rs, small));
            return said.poll(3, TimeUnit.SECONDS) + ", " + said.poll(3, TimeUnit.SECONDS);
        });
        step("own script", () -> {
            int id = getResources().getIdentifier("own", "raw", getPackageName());
            return "loaded " + new ScriptC(rs, getResources(), id) { }.getName();
        });
        step("objects", () -> {
            for (int i = 0; i < 300; i++) {
                Allocation a = Allocation.createTyped(rs, new Type.Builder(rs, Element.U8_4(rs)).setX(1000).setY(1000).create());
                a.setName("a" + i);
                a.destroy();
            }
            Allocation dropped = Allocation.createSized(rs, Element.U8(rs), 10);
            dropped.destroy();
            try {
                dropped.copyFrom(new byte[10]);
                return "WRONG";
            } catch (RuntimeException e) {
                Log.w(TAG, "objects", e);
                return e.getClass().getSimpleName();
            }
        });
        step("end", () -> {
            RenderScript other = RenderScript.create(this, RenderScript.ContextType.PROFILE);
            boolean own = other != rs;
            other.finish();
            other.destroy();
            RenderScript.releaseAllContexts();
            boolean dead = false;
            try {
                Allocation.createSized(rs, Element.U8(rs), 10);
            } catch (RuntimeException e) {
                dead = true;
            }
            rs = RenderScript.create(this);
            return own + " " + dead + " again " + off(small, blurred(small, 3), gauss(3));
        });
        Log.i(TAG, "[renderscript] done");
    }

    /** As large as `b`, all of one color. */
    private Allocation colorsIn(Bitmap b, int rgba) {
        Allocation a = Allocation.createTyped(rs, new Type.Builder(rs, Element.RGBA_8888(rs)).setX(b.getWidth()).setY(b.getHeight()).create());
        byte[] all = new byte[a.getBytesSize()];
        for (int i = 0; i < all.length; i += 4) ByteBuffer.wrap(all).putInt(i, rgba);
        a.copyFrom(all);
        return a;
    }
}
