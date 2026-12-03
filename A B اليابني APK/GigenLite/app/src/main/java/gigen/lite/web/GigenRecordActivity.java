package gigen.lite.web;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.media.projection.MediaProjectionManager;
import android.os.Build;
import android.os.Bundle;

/** نافذة شفافة تطلب إذن تسجيل الشاشة من النظام ثم تشغّل خدمة التسجيل */
public class GigenRecordActivity extends Activity {
    @Override protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        if (saved != null) return;
        MediaProjectionManager m = (MediaProjectionManager) getSystemService(Context.MEDIA_PROJECTION_SERVICE);
        try { startActivityForResult(m.createScreenCaptureIntent(), 1); }
        catch (Exception e) { GigenRecordService.state = "error"; finish(); }
    }

    @Override protected void onActivityResult(int request, int result, Intent data) {
        if (result == RESULT_OK && data != null) {
            Intent i = new Intent(this, GigenRecordService.class).putExtra("code", result).putExtra("data", data);
            if (Build.VERSION.SDK_INT >= 26) startForegroundService(i); else startService(i);
        } else GigenRecordService.state = "off";
        finish();
    }
}
