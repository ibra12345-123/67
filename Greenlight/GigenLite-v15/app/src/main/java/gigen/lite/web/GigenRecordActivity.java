package gigen.lite.web;

import android.app.Activity;
import android.content.Intent;
import android.media.projection.MediaProjectionManager;
import android.os.Build;
import android.os.Bundle;

public class GigenRecordActivity extends Activity {
    private static final int REQUEST_CAPTURE = 7201;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        MediaProjectionManager manager =
                (MediaProjectionManager) getSystemService(MEDIA_PROJECTION_SERVICE);
        if (manager == null) {
            GigenRecordService.state = "error";
            finish();
            return;
        }
        startActivityForResult(manager.createScreenCaptureIntent(), REQUEST_CAPTURE);
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != REQUEST_CAPTURE) return;
        if (resultCode != RESULT_OK || data == null) {
            GigenRecordService.state = "off";
            finish();
            return;
        }
        Intent service = new Intent(this, GigenRecordService.class)
                .setAction(GigenRecordService.START)
                .putExtra(GigenRecordService.EXTRA_RESULT_CODE, resultCode)
                .putExtra(GigenRecordService.EXTRA_RESULT_DATA, data);
        try {
            if (Build.VERSION.SDK_INT >= 26) startForegroundService(service);
            else startService(service);
        } catch (Exception e) {
            GigenRecordService.state = "error";
        }
        finish();
    }
}
