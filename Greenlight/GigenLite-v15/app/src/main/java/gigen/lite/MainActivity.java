package gigen.lite;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.net.ConnectivityManager;
import android.net.NetworkCapabilities;
import android.net.Uri;
import android.os.BatteryManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.os.storage.StorageManager;
import android.view.View;
import android.view.WindowManager;
import android.webkit.JavascriptInterface;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import gigen.lite.web.GigenWebBridge;

public class MainActivity extends Activity {
    private static final int REQUEST_IMPORT_GAME = 4101;
    private static final int REQUEST_NOTIFICATIONS = 4102;
    private static final String PREFS = "gigen_lite_games";
    private static final String GAMES_KEY = "games";
    private WebView webView;
    private GigenWebBridge gigenWeb;
    private View customView;
    private WebChromeClient.CustomViewCallback customViewCallback;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().setFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN,
                WindowManager.LayoutParams.FLAG_FULLSCREEN);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        webView = new WebView(this);
        webView.setLayoutParams(new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT));
        webView.setBackgroundColor(0xFF000000);

        WebSettings settings = webView.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);
        settings.setDatabaseEnabled(true);
        settings.setMediaPlaybackRequiresUserGesture(false);
        settings.setAllowFileAccess(true);
        settings.setAllowContentAccess(true);
        settings.setJavaScriptCanOpenWindowsAutomatically(false);
        settings.setSupportMultipleWindows(false);
        settings.setLoadsImagesAutomatically(true);
        settings.setMixedContentMode(WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE);

        gigenWeb = new GigenWebBridge(this, "shell.html");
        webView.addJavascriptInterface(gigenWeb, "GigenWeb");
        webView.addJavascriptInterface(new NativeApi(), "Android");

        webView.setWebViewClient(new WebViewClient() {
            @Override
            public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
                return interceptImportedGame(request.getUrl().toString());
            }

            @Override
            public WebResourceResponse shouldInterceptRequest(WebView view, String url) {
                return interceptImportedGame(url);
            }
        });
        webView.setWebChromeClient(new WebChromeClient() {
            @Override
            public void onShowCustomView(View view, CustomViewCallback callback) {
                if (customView != null) {
                    callback.onCustomViewHidden();
                    return;
                }
                customView = view;
                customViewCallback = callback;
                setContentView(view);
                hideSystemUi();
            }

            @Override
            public void onHideCustomView() {
                if (customView == null) return;
                setContentView(webView);
                customView = null;
                if (customViewCallback != null) customViewCallback.onCustomViewHidden();
                customViewCallback = null;
                hideSystemUi();
            }
        });

        setContentView(webView);
        hideSystemUi();
        webView.loadUrl("file:///android_asset/shell.html");
        requestNotificationPermission();
    }

    private WebResourceResponse interceptImportedGame(String url) {
        String prefix = "https://appassets.androidplatform.net/games/";
        if (url == null || !url.startsWith(prefix)) return null;
        String name = url.substring(prefix.length()).split("[?#]", 2)[0];
        name = Uri.decode(name);
        try {
            InputStream stream;
            if (name.matches("[a-f0-9-]{20,40}\\.html")) {
                File file = new File(new File(getFilesDir(), "games"), name);
                if (!file.isFile()) throw new java.io.FileNotFoundException(name);
                stream = new FileInputStream(file);
            } else {
                // Built-in games are bundled into the APK by the build workflow.
                String[] bundled = {
                    "ash-and-iron-greenlight (2).html",
                    "battle-champions-greenlight.html",
                    "jary-alwohoosh (2).html",
                    "last-command-greenlight.html",
                    "milezero (5).html",
                    "someone-is-watching-greenlight.html"
                };
                boolean allowed = false;
                for (String item : bundled) if (item.equals(name)) { allowed = true; break; }
                if (!allowed) throw new java.io.FileNotFoundException(name);
                stream = getAssets().open("games/" + name);
            }
            return new WebResourceResponse("text/html", "UTF-8", 200, "OK",
                    java.util.Collections.singletonMap("Access-Control-Allow-Origin", "*"), stream);
        } catch (Exception e) {
            return new WebResourceResponse("text/plain", "UTF-8", 404, "Not Found",
                    null, new ByteArrayInputStream(new byte[0]));
        }
    }

    private void hideSystemUi() {
        getWindow().getDecorView().setSystemUiVisibility(
                View.SYSTEM_UI_FLAG_FULLSCREEN
                | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                | View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN);
    }

    private void requestNotificationPermission() {
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS},
                    REQUEST_NOTIFICATIONS);
        }
    }

    private String readText(Uri uri) throws Exception {
        try (InputStream in = getContentResolver().openInputStream(uri);
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            if (in == null) throw new IllegalStateException("Unable to open selected file");
            byte[] buffer = new byte[8192];
            int n;
            while ((n = in.read(buffer)) != -1) {
                if (out.size() + n > 20 * 1024 * 1024)
                    throw new IllegalArgumentException("HTML file is larger than 20 MB");
                out.write(buffer, 0, n);
            }
            return out.toString("UTF-8");
        }
    }

    private String meta(String html, String key, String fallback) {
        Pattern p = Pattern.compile("<meta[^>]+name=[\\\"']gigen-" + Pattern.quote(key)
                + "[\\\"'][^>]+content=[\\\"']([^\\\"']*)[\\\"'][^>]*>",
                Pattern.CASE_INSENSITIVE);
        Matcher m = p.matcher(html);
        if (m.find()) return m.group(1).trim();
        return fallback;
    }

    private String pageTitle(String html) {
        Matcher m = Pattern.compile("<title[^>]*>(.*?)</title>",
                Pattern.CASE_INSENSITIVE | Pattern.DOTALL).matcher(html);
        return m.find() ? m.group(1).replaceAll("<[^>]+>", "").trim() : "لعبة مستوردة";
    }

    private void importSelectedGame(Uri uri) {
        try {
            String html = readText(uri);
            if (!html.toLowerCase(Locale.ROOT).contains("<html")
                    && !html.toLowerCase(Locale.ROOT).contains("<!doctype"))
                throw new IllegalArgumentException("الملف ليس صفحة HTML صالحة");
            String id = UUID.randomUUID().toString();
            String filename = id + ".html";
            File dir = new File(getFilesDir(), "games");
            if (!dir.exists() && !dir.mkdirs()) throw new IllegalStateException("Cannot create games folder");
            try (FileOutputStream out = new FileOutputStream(new File(dir, filename))) {
                out.write(html.getBytes(StandardCharsets.UTF_8));
            }

            JSONObject game = new JSONObject();
            game.put("id", id);
            game.put("title", meta(html, "title", pageTitle(html)));
            game.put("desc", meta(html, "desc", "لعبة تمت إضافتها من الجهاز"));
            game.put("genre", meta(html, "category", "other"));
            game.put("cat", meta(html, "category", "other"));
            game.put("players", meta(html, "players", "1"));
            game.put("color", meta(html, "color", "#6b7280"));
            game.put("url", "https://appassets.androidplatform.net/games/" + filename);
            game.put("user", true);

            SharedPreferences prefs = getSharedPreferences(PREFS, MODE_PRIVATE);
            JSONArray games = new JSONArray(prefs.getString(GAMES_KEY, "[]"));
            games.put(game);
            prefs.edit().putString(GAMES_KEY, games.toString()).apply();
            if (webView != null) webView.evaluateJavascript("if(window.loadGames)loadGames();", null);
        } catch (Exception e) {
            if (webView != null) {
                String message = JSONObject.quote("تعذّرت إضافة اللعبة: " + e.getMessage());
                webView.evaluateJavascript("if(window.toast)toast(" + message + ");", null);
            }
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQUEST_IMPORT_GAME && resultCode == RESULT_OK
                && data != null && data.getData() != null) {
            importSelectedGame(data.getData());
        }
    }

    private class NativeApi {
        @JavascriptInterface
        public String getGames() {
            return getSharedPreferences(PREFS, MODE_PRIVATE).getString(GAMES_KEY, "[]");
        }

        @JavascriptInterface
        public void importGame() {
            runOnUiThread(() -> {
                Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
                intent.addCategory(Intent.CATEGORY_OPENABLE);
                intent.setType("text/html");
                intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                startActivityForResult(intent, REQUEST_IMPORT_GAME);
            });
        }

        @JavascriptInterface
        public void deleteGame(String id) {
            if (id == null || !id.matches("[a-f0-9-]{20,40}")) return;
            File file = new File(new File(getFilesDir(), "games"), id + ".html");
            if (file.exists()) file.delete();
            try {
                SharedPreferences prefs = getSharedPreferences(PREFS, MODE_PRIVATE);
                JSONArray old = new JSONArray(prefs.getString(GAMES_KEY, "[]"));
                JSONArray next = new JSONArray();
                for (int i = 0; i < old.length(); i++) {
                    JSONObject item = old.optJSONObject(i);
                    if (item != null && !id.equals(item.optString("id"))) next.put(item);
                }
                prefs.edit().putString(GAMES_KEY, next.toString()).apply();
            } catch (Exception ignored) {}
        }

        @JavascriptInterface
        public void setBrightness(float value) {
            runOnUiThread(() -> {
                WindowManager.LayoutParams params = getWindow().getAttributes();
                params.screenBrightness = Math.max(0.02f, Math.min(1f, value));
                getWindow().setAttributes(params);
            });
        }

        @JavascriptInterface
        public void setFullscreen(boolean enabled) {
            runOnUiThread(() -> {
                if (enabled) hideSystemUi();
                else getWindow().getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_VISIBLE);
            });
        }

        @JavascriptInterface
        public void vibrate(int milliseconds) {
            try {
                Vibrator vibrator = (Vibrator) getSystemService(VIBRATOR_SERVICE);
                if (vibrator == null || !vibrator.hasVibrator()) return;
                long duration = Math.max(0, Math.min(10000, milliseconds));
                if (Build.VERSION.SDK_INT >= 26)
                    vibrator.vibrate(VibrationEffect.createOneShot(duration, VibrationEffect.DEFAULT_AMPLITUDE));
                else vibrator.vibrate(duration);
            } catch (Exception ignored) {}
        }

        @JavascriptInterface
        public void optimizePerformance() {
            runOnUiThread(() -> {
                if (webView != null) {
                    webView.setLayerType(View.LAYER_TYPE_HARDWARE, null);
                    if (Build.VERSION.SDK_INT >= 26)
                        webView.setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_BOUND, true);
                }
            });
        }

        @JavascriptInterface
        public String getSystemInfo() {
            int battery = -1;
            boolean charging = false;
            try {
                BatteryManager bm = (BatteryManager) getSystemService(BATTERY_SERVICE);
                if (bm != null) battery = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY);
                Intent status = registerReceiver(null,
                        new android.content.IntentFilter(Intent.ACTION_BATTERY_CHANGED));
                if (status != null) {
                    int plugged = status.getIntExtra(android.os.BatteryManager.EXTRA_PLUGGED, 0);
                    charging = plugged != 0;
                }
            } catch (Exception ignored) {}
            boolean wifi = false;
            try {
                ConnectivityManager cm = (ConnectivityManager) getSystemService(CONNECTIVITY_SERVICE);
                if (cm != null && Build.VERSION.SDK_INT >= 23) {
                    NetworkCapabilities caps = cm.getNetworkCapabilities(cm.getActiveNetwork());
                    wifi = caps != null && caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI);
                }
            } catch (Exception ignored) {}
            long free = getFilesDir().getFreeSpace() / (1024 * 1024);
            long used = 0;
            File gamesDir = new File(getFilesDir(), "games");
            File[] files = gamesDir.listFiles();
            if (files != null) for (File file : files) used += file.length();
            try {
                JSONObject info = new JSONObject();
                info.put("battery", battery);
                info.put("charging", charging);
                info.put("wifiConnected", wifi);
                info.put("freeMB", free);
                info.put("gamesMB", used / (1024 * 1024));
                return info.toString();
            } catch (Exception e) {
                return "{}";
            }
        }
    }

    @Override
    public void onBackPressed() {
        if (customView != null) {
            if (customViewCallback != null) customViewCallback.onCustomViewHidden();
            customView = null;
            customViewCallback = null;
            setContentView(webView);
            hideSystemUi();
            return;
        }
        if (webView != null && webView.canGoBack()) webView.goBack();
        else super.onBackPressed();
    }

    @Override
    protected void onDestroy() {
        if (gigenWeb != null) gigenWeb.stop();
        if (webView != null) {
            webView.removeJavascriptInterface("GigenWeb");
            webView.removeJavascriptInterface("Android");
            webView.loadUrl("about:blank");
            webView.stopLoading();
            webView.destroy();
            webView = null;
        }
        super.onDestroy();
    }
}
