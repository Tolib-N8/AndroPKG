package dev.andropkg.system.webview;

import android.util.Log;
import android.webkit.JavascriptInterface;
import java.lang.reflect.Array;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.LinkedHashSet;
import java.util.Set;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * The scripts that run in every page before its own, and the objects of addJavascriptInterface.
 * Pages call those synchronously, as on Android: a stand-in object calls
 * window.prompt("andropkg-bridge:{json}"), for which WebKit has the page wait.
 */
final class PageScripts {
    private static final String TAG = "andropkg-webview";

    private PageScripts() {}

    /**
     * The page's side of {@link Messages}: ports whose other ends the app has, and the objects of
     * WebMessageListeners.
     */
    static final String MESSAGES = "(function(){"
            + "var h=window.webkit&&webkit.messageHandlers&&webkit.messageHandlers.andropkg;if(!h||window.__andropkg)return;"
            + "var me=Math.random().toString(36).slice(2),held={},objects={},n=0;"
            + "function text(d){if(typeof d==='string')return['0',d];if(!(d instanceof ArrayBuffer))return null;"
            + "var b=new Uint8Array(d),s='';for(var i=0;i<b.length;i+=8192)s+=String.fromCharCode.apply(null,b.subarray(i,i+8192));"
            + "return['1',btoa(s)]}"
            + "function data(t,d){if(t!==1)return d;var s=atob(d),b=new Uint8Array(s.length);"
            + "for(var i=0;i<b.length;i++)b[i]=s.charCodeAt(i);return b.buffer}"
            + "function hold(id,p){held[id]=p;p.onmessage=function(e){tell('port',id,e.data,e.ports)}}"
            + "function tell(kind,to,d,ports){d=text(d);if(!d)return false;"
            + "var ids=Array.prototype.map.call(ports||[],function(p){var id=me+'.'+ ++n;hold(id,p);return id});"
            + "h.postMessage([kind,me,to,d[0],d[1],ids.join()]);return true}"
            + "function take(ids){return ids.map(function(id){var c=new MessageChannel();hold(id,c.port1);return c.port2})}"
            + "Object.defineProperty(window,'__andropkg',{value:Object.freeze({"
            + "page:function(t,d,ids,to){if(to==='*'||to===self.origin)"
            + "dispatchEvent(new MessageEvent('message',{data:data(t,d),ports:take(ids)}))},"
            + "post:function(id,t,d,ids){if(held[id])held[id].postMessage(data(t,d),take(ids))},"
            + "close:function(id){if(held[id])held[id].close();delete held[id]},"
            + "match:function(rules){var o=self.origin;return rules.some(function(r){var i=r.indexOf('://*.');"
            + "return r==='*'||r===o||i>0&&o.startsWith(r.slice(0,i+3))&&o.endsWith(r.slice(i+4))})},"
            + "object:function(name){var o=new EventTarget(),on=null;Object.defineProperties(o,{"
            + "postMessage:{value:function(d,ports){if(!tell('message',name,d,ports))throw new TypeError('Not a string or an ArrayBuffer')}},"
            + "onmessage:{get:function(){return on},set:function(f){on=typeof f==='function'?f:null}}});"
            + "o.addEventListener('message',function(e){if(on)on.call(o,e)});objects[name]=o;window[name]=o},"
            + "reply:function(to,name,t,d){if(to===me&&objects[name])objects[name].dispatchEvent(new MessageEvent('message',{data:data(t,d)}))}"
            + "})})})();";

    /** Tells of the console's messages, and of the page's size ("andropkg" in wkwebview.mm). */
    static final String PAGE = "(function(){"
            + "var h=window.webkit&&webkit.messageHandlers&&webkit.messageHandlers.andropkg;if(!h)return;"
            + "function post(a){try{h.postMessage(a)}catch(e){}}"
            + "function text(a){return Array.prototype.map.call(a,function(x){try{return String(x)}catch(e){return typeof x}}).join(' ')}"
            + "['debug','log','info','warn','error'].forEach(function(k){var was=console[k];console[k]=function(){"
            + "var at=/(?:^|@)([^@]*?):(\\d+):\\d+$/.exec((new Error().stack||'').split('\\n')[1]||'')||['','',0];"
            + "post(['console',k,text(arguments),at[1],at[2]]);return was.apply(console,arguments)}});"
            + "addEventListener('error',function(e){if(e.message)post(['console','error','Uncaught '+e.message,e.filename||'',e.lineno||0])});"
            + "addEventListener('unhandledrejection',function(e){post(['console','error','Uncaught (in promise) '+text([e.reason]),location.href,0])});"
            + "if(window!==top)return;"
            + "addEventListener('scroll',function(){post(['scroll',scrollX,scrollY])},{passive:true});"
            + "var last='',seen;function size(){var d=document.documentElement;if(!d)return;"
            + "if(seen!==d){seen=d;new ResizeObserver(size).observe(d)}"
            + "var now=['size',Math.ceil(d.scrollWidth),Math.ceil(d.getBoundingClientRect().height)];"
            + "if(String(now)!==last){last=String(now);post(now)}}"
            + "size();addEventListener('DOMContentLoaded',size);addEventListener('load',size)})();";

    /**
     * How wide a page is laid out. Unless the app asks for a "wide view port", Android ignores the
     * page's viewport tag: it is as wide as the view. And only apps that ask for it have pages
     * zoomed with two fingers.
     */
    static String viewport(boolean wide, boolean zoom, int textZoom) {
        return "(function(){if(window!==top)return;var wide=" + wide + ",zoom=" + zoom + ";"
                + "function fix(m){if(m.__andropkg)return;m.__andropkg=1;"
                + "var c=wide?m.content:'width=device-width, initial-scale=1';"
                + "if(!zoom)c=c.replace(/[,;\\s]*user-scalable\\s*=\\s*[^,;\\s]+/gi,'')+(c?', ':'')+'user-scalable=no';"
                + "if(m.content!==c)m.content=c}"
                + "function add(){var m=document.createElement('meta');m.name='viewport';"
                + "(document.head||document.documentElement).appendChild(m);fix(m)}"
                + "function all(){var l=document.querySelectorAll('meta[name=viewport i]');"
                + "for(var i=0;i<l.length;i++)fix(l[i]);return l.length}"
                + "if(!wide||!zoom){new MutationObserver(all).observe(document,{childList:true,subtree:true});"
                + "addEventListener('DOMContentLoaded',function(){if(!all())add()})}"
                + (textZoom == 100 ? "" : "document.documentElement.style.webkitTextSizeAdjust='" + textZoom + "%';")
                + "})();";
    }

    static String forInterface(String name, Object obj) {
        Set<String> methods = new LinkedHashSet<>();
        for (Method m : obj.getClass().getMethods()) {
            if (m.isAnnotationPresent(JavascriptInterface.class)) methods.add(m.getName());
        }
        Log.i(TAG, "javascript interface " + name + " " + methods);
        return "(function(n,ms){var o={},ask=window.prompt.bind(window);ms.forEach(function(m){o[m]=function(){"
                + "var r=ask('andropkg-bridge:'+JSON.stringify({o:n,m:m,a:Array.prototype.slice.call(arguments)}));"
                + "if(r===null||r===undefined)return undefined;r=JSON.parse(r);if('e' in r)throw new Error(r.e);return r.v}});"
                + "window[n]=o})(" + JSONObject.quote(name) + "," + new JSONArray(methods) + ");";
    }

    /** A page's call: {o: interface, m: method, a: [arguments]} -> {"v": result}, {"e": message} or null. */
    static String call(JSONObject call, Object obj) throws JSONException {
        String name = call.getString("m");
        JSONArray args = call.optJSONArray("a");
        int n = args == null ? 0 : args.length();
        for (Method m : obj.getClass().getMethods()) {
            if (!m.getName().equals(name) || m.getParameterCount() != n
                    || !m.isAnnotationPresent(JavascriptInterface.class)) continue;
            Class<?>[] types = m.getParameterTypes();
            Object[] values = new Object[n];
            for (int i = 0; i < n; i++) values[i] = convert(args.isNull(i) ? null : args.get(i), types[i]);
            JSONObject out = new JSONObject();
            try {
                m.setAccessible(true);  // (the object's class may not be public)
                Object r = m.invoke(obj, values);
                if (m.getReturnType() != void.class) out.put("v", r == null ? JSONObject.NULL : JSONObject.wrap(r));
            } catch (InvocationTargetException e) {
                Log.w(TAG, "javascript interface method " + name, e.getCause());
                out.put("e", "Java exception was raised during method invocation");
            } catch (IllegalAccessException e) {
                throw new IllegalStateException(e);
            }
            return out.toString();
        }
        Log.w(TAG, "no @JavascriptInterface " + call.getString("o") + "." + name + "/" + n);
        return "{\"e\":\"Method not found\"}";
    }

    private static Object convert(Object v, Class<?> t) throws JSONException {
        if (t == String.class) return v == null ? null : v.toString();
        if (t.isArray()) {
            if (!(v instanceof JSONArray)) return null;
            JSONArray from = (JSONArray) v;
            Object to = Array.newInstance(t.getComponentType(), from.length());
            for (int i = 0; i < from.length(); i++) {
                Array.set(to, i, convert(from.isNull(i) ? null : from.get(i), t.getComponentType()));
            }
            return to;
        }
        if (v == null && !t.isPrimitive()) return null;
        if (t == boolean.class || t == Boolean.class) {
            return v instanceof Boolean ? v : v != null && Boolean.parseBoolean(v.toString());
        }
        double d = v == null ? 0 : v instanceof Number ? ((Number) v).doubleValue() : parse(v.toString());
        if (t == int.class || t == Integer.class) return (int) d;
        if (t == long.class || t == Long.class) return (long) d;
        if (t == double.class || t == Double.class) return d;
        if (t == float.class || t == Float.class) return (float) d;
        if (t == short.class || t == Short.class) return (short) d;
        if (t == byte.class || t == Byte.class) return (byte) d;
        if (t == char.class || t == Character.class) return (char) d;
        return t.isInstance(v) ? v : null;
    }

    private static double parse(String s) {
        try {
            return Double.parseDouble(s);
        } catch (NumberFormatException e) {
            return 0;
        }
    }
}
