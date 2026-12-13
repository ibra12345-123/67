package gigen.lite.web;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Bundle;

/**
 * ما عاد يطلب إذن تسجيل الشاشة (MediaProjection)، لأن التسجيل الجديد
 * يرسم شاشة البث الخارجية مباشرة (راجع GigenRecordService) وما يحتاج هذا الإذن.
 * يطلب فقط إذن المايكروفون (للصوت)، ثم يشغّل خدمة التسجيل.
 */
public class GigenRecordActivity extends Activity {
    private static final int REQ_AUDIO = 2;

    @Override protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        if (saved != null) return;
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            launch();
        } else {
            requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, REQ_AUDIO);
        }
    }

    @Override public void onRequestPermissionsResult(int code, String[] perms, int[] results) {
        if (code != REQ_AUDIO) return;
        if (results.length > 0 && results[0] == PackageManager.PERMISSION_GRANTED) launch();
        else { GigenRecordService.state = "error"; finish(); }
    }

    private void launch() {
        Intent i = new Intent(this, GigenRecordService.class);
        if (Build.VERSION.SDK_INT >= 26) startForegroundService(i); else startService(i);
        finish();
    }
}
