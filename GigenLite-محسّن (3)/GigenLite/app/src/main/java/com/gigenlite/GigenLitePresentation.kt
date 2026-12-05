package com.gigenlite

import android.app.Presentation
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.os.Bundle
import android.view.Display
import android.view.ViewGroup
import android.view.WindowManager
import gigen.lite.web.GigenRecordService
import android.webkit.WebView

/**
 * شاشة HDMI المستقلة («وجهين»): تعرض الواجهة (المكتبة + الألعاب + رمز اتصال اليد) على التلفزيون،
 * وشاشة الجوال تبقى يد التحكم. الـ WebView هنا هو اللي يشغّل ويعالج كل شيء — التلفزيون مجرد عارض.
 */
class GigenLitePresentation(
    outer: Context,
    display: Display,
    private val shellFactory: (Context) -> WebView
) : Presentation(outer, display) {

    var shell: WebView? = null
        private set

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window?.setBackgroundDrawable(ColorDrawable(Color.BLACK))
        window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val w = shellFactory(context)
        shell = w
        setContentView(w)
        // اربط التسجيل بسطح شاشة التلفزيون بعد اكتمال قياس WebView.
        w.post { GigenRecordService.setTarget(window?.decorView) }
    }

    fun release() {
        GigenRecordService.setTarget(null)
        shell?.let {
            (it.parent as? ViewGroup)?.removeView(it)
            it.destroy()
        }
        shell = null
    }
}
