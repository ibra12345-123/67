package com.gigenlite

import android.annotation.SuppressLint
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Color
import android.hardware.display.DisplayManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.BatteryManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.StatFs
import android.os.VibrationEffect
import android.os.Vibrator
import android.provider.Settings
import android.text.InputType
import android.view.Display
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.webkit.WebViewAssetLoader
import gigen.lite.web.GigenWebBridge
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream

/**
 * الجوال = المعالج. الشاشة الرئيسية: يد التحكم (شكل السوني) وفي وسطها شاشة مصغّرة تعرض واجهة التطبيق.
 * - بدون HDMI: الواجهة تبقى في الشاشة المصغّرة (أو ملء الشاشة).
 * - مع HDMI (شاشة خارجية مستقلة): الواجهة كلها تنتقل للتلفزيون عبر Presentation.
 * - ربط تلفزيون (متصفح): الواجهة تبث صورة اللعبة للتلفزيون عبر PeerJS (WebRTC).
 */
class MainActivity : AppCompatActivity() {

    private val ui = Handler(Looper.getMainLooper())
    private lateinit var store: GameStore
    private lateinit var gigenWeb: GigenWebBridge
    private lateinit var loader: WebViewAssetLoader
    private lateinit var dm: DisplayManager
    private lateinit var root: FrameLayout
    private lateinit var padView: WebView
    private lateinit var shellBox: FrameLayout
    private var shell: WebView? = null
    private var presentation: GigenLitePresentation? = null
    private var fullscreen = false
    private var hole = intArrayOf(0, 0, 0, 0) // l, t, w, h بالبكسل

    private val pickGame = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri == null) return@registerForActivityResult
        val id = try { store.import(uri) } catch (_: Exception) { null }
        if (id == null) toast("الملف ما يبدو لعبة HTML صالحة")
        else { toast("تمت إضافة اللعبة ✅"); currentShell()?.evaluateJavascript("GL.refreshGames()", null) }
    }

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) { ui.post { refreshDisplays() } }
        override fun onDisplayRemoved(displayId: Int) { ui.post { refreshDisplays() } }
        override fun onDisplayChanged(displayId: Int) {}
    }

    @SuppressLint("SetJavaScriptEnabled", "ClickableViewAccessibility")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        // اطلب من أندرويد يركّز على هذا الجهاز/التطبيق: أداء ثابت بدون تذبذب حراري، وما يخفّض السطوع تلقائياً
        if (Build.VERSION.SDK_INT >= 24) try { window.setSustainedPerformanceMode(true) } catch (_: Exception) {}
        hideSystemBars()
        store = GameStore(this)
        // الجسر الذي يشغّل خادم المتصفح المحلي ويربطه بواجهة shell.html
        gigenWeb = GigenWebBridge(this, "shell.html")
        dm = getSystemService(Context.DISPLAY_SERVICE) as DisplayManager

        // نفس الأصل لكل الملفات: الواجهة + الألعاب (assets) + ألعاب المستخدم (files/games)
        loader = WebViewAssetLoader.Builder()
            .setDomain("appassets.androidplatform.net")
            .addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(this))
            .addPathHandler("/user/") { path -> serveUserGame(path) }
            .build()

        root = FrameLayout(this).apply { setBackgroundColor(Color.parseColor("#05040a")); layoutDirection = View.LAYOUT_DIRECTION_LTR }
        setContentView(root)

        padView = WebView(this).apply {
            setBackgroundColor(Color.TRANSPARENT)
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            webViewClient = object : WebViewClient() {
                override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? =
                    loader.shouldInterceptRequest(request.url)
                override fun onPageFinished(view: WebView, url: String?) {
                    view.evaluateJavascript("setMode('" + (if (presentation != null) "hdmi" else "phone") + "')", null)
                }
            }
            addJavascriptInterface(PadBridge(), "AndroidPad")
            isLongClickable = false
            setOnLongClickListener { true }
            isHapticFeedbackEnabled = false
        }
        root.addView(padView, FrameLayout.LayoutParams(-1, -1))

        shellBox = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        root.addView(shellBox, boxParams(0, 0, 10, 10))
        shellBox.visibility = View.INVISIBLE // يظهر بعد ما اليد تبلّغ مكان الفتحة

        padView.loadUrl("https://appassets.androidplatform.net/assets/pad.html")

        onBackPressedDispatcher.addCallback(this, object : androidx.activity.OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                val s = currentShell()
                if (s == null) { finish(); return }
                s.evaluateJavascript("GL.back()") { r -> if (r != "true") { isEnabled = false; onBackPressedDispatcher.onBackPressed() } }
            }
        })

        dm.registerDisplayListener(displayListener, ui)
        refreshDisplays(initial = true)
    }

    // ---------- الشاشات ----------
    private fun externalDisplay(): Display? =
        dm.getDisplays(DisplayManager.DISPLAY_CATEGORY_PRESENTATION).firstOrNull { it.displayId != Display.DEFAULT_DISPLAY }

    private fun refreshDisplays(initial: Boolean = false) {
        val ext = externalDisplay()
        val cur = presentation
        if (ext != null && (cur == null || cur.display.displayId != ext.displayId)) {
            // HDMI: الواجهة تروح للتلفزيون
            destroyPhoneShell(); closePresentation()
            val p = GigenLitePresentation(this, ext) { ctx -> newShell(ctx, hdmi = true) }
            presentation = p
            try { p.show() } catch (e: Exception) { toast("تعذّر فتح الشاشة الخارجية"); presentation = null; showPhoneShell(); return }
            shellBox.visibility = View.GONE
            padView.evaluateJavascript("setMode('hdmi')", null)
        } else if (ext == null && (cur != null || shell == null)) {
            closePresentation(); showPhoneShell()
        }
    }

    private fun showPhoneShell() {
        destroyPhoneShell()
        val w = newShell(this, hdmi = false)
        shell = w
        shellBox.addView(w, FrameLayout.LayoutParams(-1, -1))
        shellBox.visibility = View.VISIBLE
        applyBox()
        padView.evaluateJavascript("setMode('phone')", null)
    }

    private fun destroyPhoneShell() {
        shell?.let { (it.parent as? ViewGroup)?.removeView(it); it.destroy() }
        shell = null
        shellBox.removeAllViews()
    }

    private fun closePresentation() {
        presentation?.let { try { it.dismiss() } catch (_: Exception) {}; it.release() }
        presentation = null
    }

    private fun currentShell(): WebView? = presentation?.shell ?: shell

    private fun boxParams(l: Int, t: Int, w: Int, h: Int) =
        FrameLayout.LayoutParams(w, h, Gravity.LEFT or Gravity.TOP).apply { leftMargin = l; topMargin = t }

    private fun applyBox() {
        if (presentation != null) return
        if (fullscreen) { shellBox.layoutParams = FrameLayout.LayoutParams(-1, -1); padView.visibility = View.INVISIBLE }
        else {
            padView.visibility = View.VISIBLE
            if (hole[2] > 0 && hole[3] > 0) shellBox.layoutParams = boxParams(hole[0], hole[1], hole[2], hole[3])
        }
        shellBox.requestLayout()
    }

    // ---------- الواجهة (shell) ----------
    @SuppressLint("SetJavaScriptEnabled")
    private fun newShell(ctx: Context, hdmi: Boolean): WebView = WebView(ctx).apply {
        setBackgroundColor(Color.BLACK)
        settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            mediaPlaybackRequiresUserGesture = false
            allowFileAccess = false
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            cacheMode = WebSettings.LOAD_DEFAULT
        }
        webViewClient = assetClient()
        addJavascriptInterface(ShellBridge(), "Android")
        addJavascriptInterface(gigenWeb, "GigenWeb")
        loadUrl("https://appassets.androidplatform.net/assets/shell.html" + if (hdmi) "?hdmi=1" else "")
    }

    private fun assetClient() = object : WebViewClient() {
        override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? =
            loader.shouldInterceptRequest(request.url)
    }

    private fun serveUserGame(path: String): WebResourceResponse? {
        val f = File(store.userDir, path)
        return if (f.isFile && f.canonicalPath.startsWith(store.userDir.canonicalPath + File.separator))
            WebResourceResponse("text/html", "utf-8", FileInputStream(f)) else null
    }

    /** يُستدعى من صفحة الواجهة (shell) */
    inner class ShellBridge {
        @JavascriptInterface fun getGames(): String = store.listJson()
        @JavascriptInterface fun setPrice(id: String, price: Double) { store.setPrice(id, price) }
        @JavascriptInterface fun importGame() { ui.post { pickGame.launch(arrayOf("text/html", "text/plain", "application/octet-stream", "*/*")) } }
        @JavascriptInterface fun deleteGame(id: String) {
            ui.post {
                AlertDialog.Builder(this@MainActivity).setTitle("حذف اللعبة؟").setMessage(id)
                    .setPositiveButton("حذف") { _, _ ->
                        if (store.delete(id)) currentShell()?.evaluateJavascript("GL.refreshGames()", null)
                    }.setNegativeButton("إلغاء", null).show()
            }
        }
        @JavascriptInterface fun askTvCode(current: String) {
            ui.post {
                val input = EditText(this@MainActivity).apply {
                    inputType = InputType.TYPE_CLASS_NUMBER; setText(current); hint = "0000"
                    textAlignment = View.TEXT_ALIGNMENT_CENTER; textSize = 28f
                    filters = arrayOf(android.text.InputFilter.LengthFilter(4))
                }
                AlertDialog.Builder(this@MainActivity)
                    .setTitle("رمز التلفزيون")
                    .setMessage("اكتب الرمز الظاهر في صفحة التلفزيون (ملف المتصفح)")
                    .setView(input)
                    .setPositiveButton("اتصال") { _, _ ->
                        val c = input.text.toString().filter { it.isDigit() }
                        currentShell()?.evaluateJavascript("GL.connectTv('$c')", null)
                    }
                    .setNeutralButton("فصل") { _, _ -> currentShell()?.evaluateJavascript("GL.connectTv('')", null) }
                    .setNegativeButton("إلغاء", null).show()
            }
        }
        @JavascriptInterface fun setFullscreen(on: Boolean) { ui.post { fullscreen = on; applyBox() } }
        // ملاحظة: الاسم الآن يُطلب بكيبورد النظام الخاص داخل shell.html نفسه (GL.keyboard)
        // وليس بنافذة أندرويد الأصلية — عشان ما نعتمد على كيبورد أندرويد إطلاقاً.
        // اهتزاز قابل للتحكم: مدة + شدة (1-255). شدة 0 أو ما أُرسلت = الافتراضية.
        @JavascriptInterface fun vibrate(ms: Int, intensity: Int) {
            val v = getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator ?: return
            val dur = ms.toLong().coerceIn(1, 1500)
            if (Build.VERSION.SDK_INT >= 26) {
                val amp = if (intensity in 1..255) intensity else VibrationEffect.DEFAULT_AMPLITUDE
                v.vibrate(VibrationEffect.createOneShot(dur, amp))
            } else { @Suppress("DEPRECATION") v.vibrate(dur) }
        }
        // نمط اهتزاز: أرقام مللي ثانية مفصولة بفواصل، بالتبادل تشغيل/إيقاف — مثال: "100,50,100,50,300"
        @JavascriptInterface fun vibratePattern(pattern: String) {
            val v = getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator ?: return
            val arr = pattern.split(",").mapNotNull { it.trim().toLongOrNull()?.coerceIn(0, 2000) }
            if (arr.isEmpty()) return
            if (Build.VERSION.SDK_INT >= 26) v.vibrate(VibrationEffect.createWaveform(arr.toLongArray(), -1))
            else { @Suppress("DEPRECATION") v.vibrate(arr.toLongArray(), -1) }
        }
        @JavascriptInterface fun stopVibrate() {
            (getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator)?.cancel()
        }
        // يرسل محتوى بسيط ("لمس"/"معلومة"/"إيقاف") لمنطقة الشاشة الثانية في اليد — تشتغل وقت HDMI فقط
        @JavascriptInterface fun secondScreen(kind: String, text: String) {
            ui.post { padView.evaluateJavascript("GL.secondScreen('${kind.replace("'", "")}','${text.replace("'", "").replace("\n", " ")}')", null) }
        }
        @JavascriptInterface fun setBrightness(v: Float) {
            ui.post {
                val lp = window.attributes
                lp.screenBrightness = v.coerceIn(0.02f, 1f)
                window.attributes = lp
            }
        }
        @JavascriptInterface fun getSystemInfo(): String {
            val o = JSONObject()
            try {
                val bi = applicationContext.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
                val level = bi?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
                val scale = bi?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1
                val pct = if (level >= 0 && scale > 0) (level * 100 / scale) else -1
                val status = bi?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
                val charging = status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL
                val tempTenths = bi?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE) ?: Int.MIN_VALUE
                o.put("battery", pct)
                o.put("charging", charging)
                o.put("tempC", if (tempTenths != Int.MIN_VALUE) tempTenths / 10.0 else JSONObject.NULL)
                if (Build.VERSION.SDK_INT >= 28 && bi != null) {
                    val remain = (getSystemService(Context.BATTERY_SERVICE) as BatteryManager).computeChargeTimeRemaining()
                    o.put("chargeMinutes", if (charging && remain > 0) (remain / 60000) else JSONObject.NULL)
                } else o.put("chargeMinutes", JSONObject.NULL)
            } catch (_: Exception) { o.put("battery", -1) }
            try {
                val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
                val caps = cm.getNetworkCapabilities(cm.activeNetwork)
                val wifi = caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
                o.put("wifiConnected", wifi)
                if (wifi) {
                    val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
                    @Suppress("DEPRECATION") val rssi = wm.connectionInfo?.rssi ?: -127
                    @Suppress("DEPRECATION") o.put("wifiLevel", WifiManager.calculateSignalLevel(rssi, 5))
                } else o.put("wifiLevel", 0)
            } catch (_: Exception) { o.put("wifiConnected", false); o.put("wifiLevel", 0) }
            try {
                val used = store.userDir.walkTopDown().filter { it.isFile }.sumOf { it.length() }
                val sf = StatFs(store.userDir.path)
                o.put("gamesMB", used / (1024 * 1024))
                o.put("freeMB", (sf.availableBytes) / (1024 * 1024))
            } catch (_: Exception) {}
            return o.toString()
        }
        @JavascriptInterface fun optimizePerformance() {
            ui.post {
                try {
                    val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
                    if (!pm.isIgnoringBatteryOptimizations(packageName)) {
                        val i = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName"))
                        startActivity(i)
                    } else toast("الأداء محسّن مسبقاً ✅")
                } catch (_: Exception) { toast("تعذّر فتح إعدادات الأداء") }
            }
        }
    }

    /** يُستدعى من صفحة اليد (pad.html) — بدون أي رمز أو شبكة */
    inner class PadBridge {
        @JavascriptInterface fun onBtn(i: Int, pressed: Boolean) {
            ui.post { currentShell()?.evaluateJavascript("GL.localBtn($i,$pressed)", null) }
        }
        @JavascriptInterface fun onAxes(a: Double, b: Double, c: Double, d: Double) {
            ui.post { currentShell()?.evaluateJavascript("GL.localAxes($a,$b,$c,$d)", null) }
        }
        @JavascriptInterface fun onHole(l: Double, t: Double, w: Double, h: Double) {
            val d = resources.displayMetrics.density
            ui.post {
                hole = intArrayOf((l * d).toInt(), (t * d).toInt(), (w * d).toInt(), (h * d).toInt())
                applyBox()
            }
        }
        // لمس منطقة "الشاشة الثانية" في اليد (تشتغل وقت HDMI بس) — نرحّلها للعبة الحالية
        @JavascriptInterface fun onTouchXY(x: Double, y: Double, down: Boolean) {
            ui.post { currentShell()?.evaluateJavascript("GL.touchXY($x,$y,$down)", null) }
        }
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()

    private fun hideSystemBars() {
        @Suppress("DEPRECATION")
        window.decorView.systemUiVisibility = (View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or View.SYSTEM_UI_FLAG_FULLSCREEN or
            View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_LAYOUT_STABLE or
            View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) hideSystemBars()
    }

    override fun onDestroy() {
        dm.unregisterDisplayListener(displayListener)
        closePresentation()
        destroyPhoneShell()
        if (::gigenWeb.isInitialized) gigenWeb.stop()
        padView.destroy()
        super.onDestroy()
    }
}
