package gigen.lite.web;

import android.content.Context;
import android.content.Intent;
import android.hardware.display.DisplayManager;
import android.media.AudioAttributes;
import android.os.Build;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.webkit.JavascriptInterface;
import java.io.*;
import java.util.List;

/**
 * الجسر بين واجهة جيرين لايت والسيرفر المحلي.
 *
 * التركيب (في Activity الجوال، قبل webView.loadUrl):
 *     gigenWeb = new gigen.lite.web.GigenWebBridge(this, "shell.html");   // مسار الملف داخل assets
 *     webView.addJavascriptInterface(gigenWeb, "GigenWeb");
 * وفي onDestroy:
 *     gigenWeb.stop();
 * والصلاحية في AndroidManifest.xml:
 *     <uses-permission android:name="android.permission.INTERNET" />
 */
public class GigenWebBridge {
    private final Context ctx;
    private final String asset;
    /** سيرفر واحد لكل التطبيق: واجهة الجوال وواجهة HDMI (كل وحدة لها WebView وجسر) تشتغل على نفس السيرفر والرمز */
    private static GigenServer server;
    private static final Object LOCK = new Object();

    public GigenWebBridge(Context context, String shellAssetPath) {
        ctx = context.getApplicationContext();
        asset = shellAssetPath;
    }

    private static String urlsJson(int port) {
        List<String> ips = GigenServer.localAddresses();
        StringBuilder b = new StringBuilder("[");
        for (int i = 0; i < ips.size(); i++) {
            if (i > 0) b.append(',');
            b.append("\"http://").append(ips.get(i)).append(':').append(port).append('"');
        }
        return b.append(']').toString();
    }

    @JavascriptInterface
    public String start(String code) {
        synchronized (LOCK) {
            try {
                if (server == null) {
                    server = new GigenServer(readAsset());
                    server.setAppListener(m -> {            // "v|القوة|النمط"
                        String[] p = m.split("\\|");
                        if (p.length == 3 && p[0].equals("v")) try { vibrate(p[2], Integer.parseInt(p[1])); } catch (NumberFormatException ignored) {}
                    });
                }
                int port = server.start(code);
                return "{\"ok\":true,\"code\":\"" + server.code() + "\",\"port\":" + port + ",\"urls\":" + urlsJson(port) + "}";
            } catch (Exception e) {
                return "{\"ok\":false}";
            }
        }
    }

    /** حالة السيرفر الكاملة (واجهة HDMI تسألها كل لحظة عشان تتصل وتعرض الرابط والرمز) */
    @JavascriptInterface
    public String info() {
        synchronized (LOCK) {
            if (server == null || !server.running()) return "{\"running\":false}";
            String st = server.statusJson();   // {"running":..,"port":..,"code":..,"screens":..,"pads":..,"hdmi":..}
            return st.substring(0, st.length() - 1) + ",\"urls\":" + urlsJson(server.port()) + "}";
        }
    }

    @JavascriptInterface public void stop() { synchronized (LOCK) { if (server != null) { server.stop(); server = null; } } }
    @JavascriptInterface public void putGame(String id, String html) { synchronized (LOCK) { if (server != null) server.putGame(id, html); } }
    /** يسجّل ملف خارجي (فيديو/صوت/صورة) بصيغة base64 ليصير متاح على http://.../asset/<id> بدعم Range */
    @JavascriptInterface public void putAssetBase64(String id, String base64, String mime) {
        synchronized (LOCK) {
            if (server == null) return;
            try { server.putAsset(id, android.util.Base64.decode(base64, android.util.Base64.DEFAULT), mime); } catch (Exception ignored) {}
        }
    }
    @JavascriptInterface public void removeAsset(String id) { synchronized (LOCK) { if (server != null) server.removeAsset(id); } }
    @JavascriptInterface public void setLibrary(String json) { synchronized (LOCK) { if (server != null) server.setLibrary(json); } }
    @JavascriptInterface public void send(String json) { synchronized (LOCK) { if (server != null) server.sendFromApp(json); } }
    @JavascriptInterface public String status() { synchronized (LOCK) { return server != null ? server.statusJson() : "{\"running\":false,\"screens\":0,\"pads\":0,\"hdmi\":0}"; } }

    /* ---------- الهزاز: pattern = "هز,توقف,هز" بالملي ثانية، amplitude من 0 إلى 255 ---------- */
    @SuppressWarnings("deprecation")
    @JavascriptInterface public void vibrate(String pattern, int amplitude) {
        try {
            Vibrator v = (Vibrator) ctx.getSystemService(Context.VIBRATOR_SERVICE);
            if (v == null || !v.hasVibrator()) return;
            String[] p = pattern.split(",");
            long[] t = new long[Math.min(p.length, 32) + 1];     // أول خانة = تأخير صفر
            long total = 0;
            for (int i = 1; i < t.length; i++) { t[i] = Math.max(0, Math.min(10000, Long.parseLong(p[i - 1].trim()))); if (i % 2 == 1) total += t[i]; }
            v.cancel();
            if (total == 0 || amplitude <= 0) return;
            AudioAttributes use = new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_GAME).build();
            if (Build.VERSION.SDK_INT >= 26) {
                int[] a = new int[t.length];
                for (int i = 1; i < a.length; i += 2) a[i] = v.hasAmplitudeControl() ? Math.min(255, amplitude) : VibrationEffect.DEFAULT_AMPLITUDE;
                v.vibrate(VibrationEffect.createWaveform(t, a, -1), use);
            } else v.vibrate(t, -1, use);
        } catch (Exception ignored) {}
    }

    /** هل فيه شاشة خارجية (HDMI) موصولة */
    @JavascriptInterface public boolean hasExternal() {
        DisplayManager d = (DisplayManager) ctx.getSystemService(Context.DISPLAY_SERVICE);
        return d != null && d.getDisplays(DisplayManager.DISPLAY_CATEGORY_PRESENTATION).length > 0;
    }

    /* ---------- تسجيل الشاشة ---------- */
    @JavascriptInterface public void recStart() {
        if (!"off".equals(GigenRecordService.state) && !"error".equals(GigenRecordService.state)) return;
        GigenRecordService.state = "starting";
        try { ctx.startActivity(new Intent(ctx, GigenRecordActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); }
        catch (Exception e) { GigenRecordService.state = "error"; }
    }

    @JavascriptInterface public void recStop() {
        if ("on".equals(GigenRecordService.state))
            ctx.startService(new Intent(ctx, GigenRecordService.class).setAction(GigenRecordService.STOP));
    }

    @JavascriptInterface public String recState() { return GigenRecordService.state; }

    private String readAsset() throws IOException {
        try (InputStream in = ctx.getAssets().open(asset)) {
            ByteArrayOutputStream o = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            for (int n; (n = in.read(buf)) > 0; ) o.write(buf, 0, n);
            return o.toString("UTF-8");
        }
    }
}
