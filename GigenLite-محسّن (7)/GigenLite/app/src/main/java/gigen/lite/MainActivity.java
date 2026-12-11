package gigen.lite;

import android.app.Activity;
import android.os.Bundle;
import android.view.View;
import android.view.Window;
import android.webkit.WebChromeClient;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Toast;
import android.content.Context;
import android.os.Vibrator;
import android.os.Build;
import android.os.VibrationEffect;
import android.provider.Settings;
import android.util.DisplayMetrics;
import org.json.JSONArray;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import gigen.lite.web.GigenWebBridge;

public class MainActivity extends Activity {
    private WebView webView;
    private GigenWebBridge bridge;

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        getWindow().setStatusBarColor(android.graphics.Color.BLACK);
        getWindow().setNavigationBarColor(android.graphics.Color.BLACK);
        webView = new WebView(this);
        webView.setBackgroundColor(android.graphics.Color.BLACK);
        WebSettings settings = webView.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);
        settings.setAllowFileAccess(true);
        settings.setAllowContentAccess(true);
        settings.setMediaPlaybackRequiresUserGesture(false);
        webView.setWebViewClient(new WebViewClient());
        webView.setWebChromeClient(new WebChromeClient());
        bridge = new GigenWebBridge(this, "shell.html");
        webView.addJavascriptInterface(bridge, "GigenWeb");
        webView.addJavascriptInterface(new NativeApi(this), "AN");
        setContentView(webView);
        webView.loadUrl("file:///android_asset/shell.html");
    }

    @Override public void onBackPressed() {
        if (webView != null && webView.canGoBack()) webView.goBack();
        else super.onBackPressed();
    }

    @Override protected void onDestroy() {
        if (bridge != null) bridge.stop();
        if (webView != null) { webView.removeJavascriptInterface("GigenWeb"); webView.removeJavascriptInterface("AN"); webView.destroy(); }
        super.onDestroy();
    }

    public final class NativeApi {
        private final Context context;
        NativeApi(Context c) { context = c.getApplicationContext(); }
        @android.webkit.JavascriptInterface public String getGames() {
            try (InputStream in = context.getAssets().open("games/index.json");
                 ByteArrayOutputStream out = new ByteArrayOutputStream()) {
                byte[] b = new byte[8192]; int n;
                while ((n = in.read(b)) > 0) out.write(b, 0, n);
                return out.toString("UTF-8");
            } catch (Exception e) { return "[]"; }
        }
        @android.webkit.JavascriptInterface public String getSystemInfo() {
            DisplayMetrics m = context.getResources().getDisplayMetrics();
            return "{\"width\":"+m.widthPixels+",\"height\":"+m.heightPixels+",\"density\":"+m.density+"}";
        }
        @android.webkit.JavascriptInterface public void vibrate(int ms) {
            try {
                Vibrator v=(Vibrator)context.getSystemService(VIBRATOR_SERVICE);
                if(v!=null && v.hasVibrator()) {
                    if(Build.VERSION.SDK_INT>=26) v.vibrate(VibrationEffect.createOneShot(Math.max(1,Math.min(ms,1000)),VibrationEffect.DEFAULT_AMPLITUDE));
                    else v.vibrate(Math.max(1,Math.min(ms,1000)));
                }
            } catch(Exception ignored) {}
        }
        @android.webkit.JavascriptInterface public void setBrightness(float value) {
            // Screen brightness remains controlled by Android system settings.
        }
        @android.webkit.JavascriptInterface public void optimizePerformance() { }
        @android.webkit.JavascriptInterface public void setFullscreen(boolean enabled) {
            runOnUiThread(() -> {
                if(enabled) getWindow().getDecorView().setSystemUiVisibility(
                    View.SYSTEM_UI_FLAG_FULLSCREEN | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION |
                    View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY | View.SYSTEM_UI_FLAG_LAYOUT_STABLE);
                else getWindow().getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_VISIBLE);
            });
        }
        @android.webkit.JavascriptInterface public void importGame() { }
        @android.webkit.JavascriptInterface public void deleteGame(String id) { }
    }
}