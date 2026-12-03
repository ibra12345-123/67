package gigen.lite.web;

import android.content.Context;
import android.content.Intent;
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
    private GigenServer server;

    public GigenWebBridge(Context context, String shellAssetPath) {
        ctx = context.getApplicationContext();
        asset = shellAssetPath;
    }

    @JavascriptInterface
    public synchronized String start(String code) {
        try {
            if (server == null) server = new GigenServer(readAsset());
            int port = server.start(code);
            List<String> ips = GigenServer.localAddresses();
            StringBuilder b = new StringBuilder("{\"ok\":true,\"urls\":[");
            for (int i = 0; i < ips.size(); i++) {
                if (i > 0) b.append(',');
                b.append("\"http://").append(ips.get(i)).append(':').append(port).append('"');
            }
            return b.append("]}").toString();
        } catch (Exception e) {
            return "{\"ok\":false}";
        }
    }

    @JavascriptInterface public synchronized void stop() { if (server != null) { server.stop(); server = null; } }
    @JavascriptInterface public synchronized void putGame(String id, String html) { if (server != null) server.putGame(id, html); }
    @JavascriptInterface public synchronized void setLibrary(String json) { if (server != null) server.setLibrary(json); }
    @JavascriptInterface public synchronized void send(String json) { if (server != null) server.sendFromApp(json); }
    @JavascriptInterface public synchronized String status() { return server != null ? server.statusJson() : "{\"screens\":0,\"pads\":0}"; }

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
