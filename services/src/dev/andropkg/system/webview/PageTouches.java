package dev.andropkg.system.webview;

import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.Message;
import android.view.MotionEvent;
import android.view.ViewConfiguration;
import android.view.ViewParent;
import android.webkit.WebView;

import dev.andropkg.system.Hidden;

import org.json.JSONArray;
import org.json.JSONException;

/**
 * A WebView's touches. The finger on the page is WebKit's business: iOS gives it the touch itself.
 * The WebView gets it as well (runtime/graphics/web_layers.h), so that the app's listeners and the
 * views around it work: what they use, the page loses. Touches that come from the app itself are
 * taps with a script.
 */
final class PageTouches {
    /** What is at a point of the page (as fractions of its size): {type, address, link, text, picture}. */
    private static final String HIT = "(function(x,y){var v=window.visualViewport||{width:innerWidth,height:innerHeight,offsetLeft:0,offsetTop:0},"
            + "e=document.elementFromPoint(x*v.width+v.offsetLeft,y*v.height+v.offsetTop);if(!e)return [0,'','','',''];"
            + "var a=e.closest('a[href]'),i=e.tagName=='IMG'?e.src:'',h=a?a.href:'',t=0,s='';"
            + "if(i){t=a?8:5;s=i}else if(a){t=7;s=h;"
            + "if(/^tel:/i.test(h)){t=2;s=decodeURIComponent(h.slice(4))}"
            + "else if(/^mailto:/i.test(h)){t=4;s=decodeURIComponent(h.slice(7))}"
            + "else if(/^geo:0,0\\?q=/i.test(h)){t=3;s=decodeURIComponent(h.slice(10))}}"
            + "else if(e.isContentEditable||/^(TEXTAREA|INPUT)$/.test(e.tagName)&&!/^(button|checkbox|radio|submit|image|reset|file|range|color)$/.test(e.type))t=9;"
            + "return [t,s,h,a?a.textContent:'',i]})(%f,%f)";
    private static final String CLICK = "(function(x,y){var v=window.visualViewport||{width:innerWidth,height:innerHeight,offsetLeft:0,offsetTop:0},"
            + "X=x*v.width+v.offsetLeft,Y=y*v.height+v.offsetTop,e=document.elementFromPoint(X,Y);if(!e)return;"
            + "var f=e.closest('input,textarea,select,button,a[href],[tabindex],[contenteditable]');if(f)f.focus();"
            + "['pointerdown','mousedown','pointerup','mouseup'].forEach(function(n){e.dispatchEvent(new (n[0]=='p'?PointerEvent:MouseEvent)"
            + "(n,{bubbles:true,cancelable:true,view:window,clientX:X,clientY:Y}))});"
            + "if(e.click)e.click();else e.dispatchEvent(new MouseEvent('click',{bubbles:true,cancelable:true,view:window,clientX:X,clientY:Y}))})(%f,%f)";

    private final WkWebView page;
    private final WebView view;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private boolean down, moved, own;  // a finger is down; it has moved; the page sees it itself
    private float x, y;
    private long at;
    private JSONArray hit = new JSONArray();
    private final Runnable held = this::held;

    PageTouches(WkWebView page, WebView view) {
        this.page = page;
        this.view = view;
    }

    /** onTouchEvent. `byPage`: the page sees this one itself. */
    boolean event(MotionEvent e, boolean byPage) {
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                down = true;
                moved = false;
                own = byPage;
                x = e.getX();
                y = e.getY();
                at = e.getEventTime();
                page.focus();
                look();
                ui.removeCallbacks(held);
                ui.postDelayed(held, ViewConfiguration.getLongPressTimeout());
                break;
            case MotionEvent.ACTION_MOVE:
            case MotionEvent.ACTION_POINTER_DOWN:
                int slop = ViewConfiguration.get(view.getContext()).getScaledTouchSlop();
                if (e.getPointerCount() > 1 || Math.hypot(e.getX() - x, e.getY() - y) > slop) {
                    moved = true;
                    ui.removeCallbacks(held);
                }
                break;
            case MotionEvent.ACTION_UP:
                boolean tapped = down && !moved && !own && e.getEventTime() - at < ViewConfiguration.getLongPressTimeout();
                end();
                if (tapped) page.script(CLICK, x, y, null);
                break;
            case MotionEvent.ACTION_CANCEL:
                end();
                break;
            default:
        }
        return true;
    }

    void end() {
        down = false;
        ui.removeCallbacks(held);
    }

    /** The page scrolls under the finger: the views around this one leave it to it, as with Chromium. */
    void scrolled() {
        ViewParent p = view.getParent();
        if (down && moved && p != null) p.requestDisallowInterceptTouchEvent(true);
    }

    /** A long press: the app's listener or context menu; if there is none, the page selects text. */
    private void held() {
        if (!down || !view.isAttachedToWindow() || !view.performLongClick(x, y)) return;
        end();
        page.untouch();
    }

    private void look() {
        hit = new JSONArray();
        page.script(HIT, x, y, r -> {
            try {
                hit = new JSONArray(r);
            } catch (JSONException e) {
                hit = new JSONArray();
            }
        });
    }

    WebView.HitTestResult result() {
        WebView.HitTestResult r = (WebView.HitTestResult) Hidden.newInstance(WebView.HitTestResult.class);
        Hidden.call(r, "setType", hit.optInt(0, 0));
        if (hit.optInt(0, 0) != 0 && hit.optInt(0, 0) != 9) Hidden.call(r, "setExtra", hit.optString(1));
        return r;
    }

    /** requestFocusNodeHref, requestImageRef. */
    void tell(Message m, boolean image) {
        if (m == null) return;
        Bundle b = m.getData();
        String link = hit.optString(2, ""), src = hit.optString(4, "");
        if (image) {
            b.putString("url", src.isEmpty() ? null : src);
        } else {
            b.putString("url", link.isEmpty() ? null : link);
            b.putString("title", hit.optString(3, ""));
            b.putString("src", src.isEmpty() ? null : src);
        }
        m.setData(b);
        m.sendToTarget();
    }
}
