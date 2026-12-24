package dev.andropkg.test.web;

import android.app.Activity;
import android.app.Dialog;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.webkit.WebResourceRequest;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;

/**
 * What an app draws over a web page, and who gets the touches there (scripts/test-mac.sh looks at
 * pixels and touches; ANDROPKG_TEST_LAYERS=1). The page is red, with a link at its top.
 */
public class LayersActivity extends Activity {
    private static final String PAGE = "<html><head><meta name=viewport content='width=device-width'></head>"
            + "<body style='margin:0;background:%s'><a href='https://layers.test/link' style='display:block;height:200px'>link</a>"
            + "<div style='height:%dpx'></div></body></html>";
    private final Handler ui = new Handler(Looper.getMainLooper());
    private FrameLayout root;
    private WebView web;

    private static void log(String s) { MainActivity.log(s); }

    private View block(int color, int left, int top) {
        View v = new View(this);
        v.setBackgroundColor(color);
        FrameLayout.LayoutParams p = new FrameLayout.LayoutParams(300, 300);
        p.leftMargin = left;
        p.topMargin = top;
        v.setLayoutParams(p);
        return v;
    }

    /** Uses touches without a sign that it would. */
    private static class Quiet extends View {
        Quiet(Context c) { super(c); }

        @Override
        public boolean dispatchTouchEvent(MotionEvent e) {
            if (e.getActionMasked() == MotionEvent.ACTION_UP) log("quiet view touched");
            return true;
        }
    }

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        root = new FrameLayout(this);
        web = new WebView(this);
        web.setLayerType(View.LAYER_TYPE_HARDWARE, null);
        web.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView v, WebResourceRequest r) {
                log("link " + r.getUrl());
                ui.postDelayed(LayersActivity.this::translucent, 500);
                return true;
            }

            @Override public void onPageFinished(WebView v, String url) { log("layers page"); }
        });
        web.setOnTouchListener((v, e) -> {
            if (e.getActionMasked() == MotionEvent.ACTION_UP) {
                ui.postDelayed(() -> log("hit " + web.getHitTestResult().getType() + " " + web.getHitTestResult().getExtra()), 300);
            }
            return false;
        });
        web.setOnLongClickListener(v -> {
            log("long click " + web.getHitTestResult().getType());
            return true;
        });
        root.addView(web);
        View button = block(Color.BLUE, 500, 1200);
        button.setOnClickListener(v -> dialog());
        root.addView(button);
        Quiet quiet = new Quiet(this);
        quiet.setBackgroundColor(0x8000ff00);
        quiet.setLayoutParams(block(0, 100, 1200).getLayoutParams());
        root.addView(quiet);
        setContentView(root);
        web.loadDataWithBaseURL("https://layers.test/", String.format(PAGE, "#f00", 100), "text/html", null, null);
    }

    private void dialog() {
        Dialog d = new Dialog(this);
        View content = new View(this);
        content.setBackgroundColor(Color.GREEN);
        d.setContentView(content, new ViewGroup.LayoutParams(600, 600));
        d.setOnCancelListener(x -> log("dialog gone"));
        d.show();
        log("dialog shown");
    }

    /** A page without a background: over a colour, then over a view. */
    private void translucent() {
        web.setBackgroundColor(Color.TRANSPARENT);
        root.setBackgroundColor(Color.CYAN);
        log("translucent over a colour");
        ui.postDelayed(() -> {
            View behind = new View(this);
            behind.setBackgroundColor(Color.YELLOW);
            root.addView(behind, 0);
            log("translucent over a view");
            ui.postDelayed(this::picture, 1500);
        }, 1500);
    }

    /** The app looks at the page itself, then puts it into a list that scrolls. */
    private void picture() {
        Bitmap b = Bitmap.createBitmap(web.getWidth(), web.getHeight(), Bitmap.Config.ARGB_8888);
        web.draw(new Canvas(b));
        log("picture " + Integer.toHexString(b.getPixel(500, 1000)));
        ScrollView scroll = new ScrollView(this);
        LinearLayout column = new LinearLayout(this);
        column.setOrientation(LinearLayout.VERTICAL);
        scroll.addView(column);
        web = new WebView(this);
        column.addView(web, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        web.loadDataWithBaseURL("https://layers.test/", String.format(PAGE, "#f00", 3000), "text/html", null, null);
        setContentView(scroll);
        scroll.setOnScrollChangeListener((v, x, y, wasX, wasY) -> {
            if (y <= 300 || wasY > 300) return;
            log("the list scrolls");
            ui.postDelayed(() -> {
                log("layers done");
                finish();
            }, 1500);
        });
    }
}
