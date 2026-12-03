package gigen.lite.web;

import android.app.*;
import android.content.*;
import android.content.pm.ServiceInfo;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.MediaRecorder;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.net.Uri;
import android.os.*;
import android.provider.MediaStore;
import android.util.DisplayMetrics;
import android.view.WindowManager;
import java.io.File;

/** تسجيل شاشة الجوال (صورة بدون صوت) إلى ملف MP4 */
public class GigenRecordService extends Service {
    public static volatile String state = "off";   // off | starting | on | error
    static final String STOP = "gigen.lite.web.STOP";

    private MediaProjection projection;
    private VirtualDisplay display;
    private MediaRecorder recorder;
    private ParcelFileDescriptor file;
    private Uri uri;
    private boolean recording;

    @Override public IBinder onBind(Intent i) { return null; }

    @Override public int onStartCommand(Intent intent, int flags, int id) {
        if (intent == null || STOP.equals(intent.getAction())) { finishRecording("off"); return START_NOT_STICKY; }
        if (recording) return START_NOT_STICKY;
        try {
            foreground();   // لازم قبل getMediaProjection
            MediaProjectionManager m = (MediaProjectionManager) getSystemService(Context.MEDIA_PROJECTION_SERVICE);
            projection = m.getMediaProjection(intent.getIntExtra("code", 0), (Intent) intent.getParcelableExtra("data"));
            projection.registerCallback(new MediaProjection.Callback() {
                @Override public void onStop() { finishRecording("off"); }
            }, new Handler(Looper.getMainLooper()));

            DisplayMetrics d = new DisplayMetrics();
            ((WindowManager) getSystemService(Context.WINDOW_SERVICE)).getDefaultDisplay().getRealMetrics(d);
            float s = Math.min(1f, 1280f / Math.max(d.widthPixels, d.heightPixels));
            int w = ((int) (d.widthPixels * s)) / 16 * 16, h = ((int) (d.heightPixels * s)) / 16 * 16;

            recorder = new MediaRecorder();
            recorder.setVideoSource(MediaRecorder.VideoSource.SURFACE);
            recorder.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4);
            recorder.setVideoEncoder(MediaRecorder.VideoEncoder.H264);
            recorder.setVideoSize(w, h);
            recorder.setVideoFrameRate(30);
            recorder.setVideoEncodingBitRate(8000000);
            openOutput("gigen-" + System.currentTimeMillis() + ".mp4");
            recorder.prepare();
            display = projection.createVirtualDisplay("gigen", w, h, d.densityDpi,
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, recorder.getSurface(), null, null);
            recorder.start();
            recording = true;
            state = "on";
        } catch (Exception e) {
            finishRecording("error");
        }
        return START_NOT_STICKY;
    }

    /** أندرويد 10 وأحدث: Movies/GigenLite في المعرض. الأقدم: مجلد أفلام التطبيق. */
    private void openOutput(String name) throws Exception {
        if (Build.VERSION.SDK_INT >= 29) {
            ContentValues v = new ContentValues();
            v.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
            v.put(MediaStore.MediaColumns.MIME_TYPE, "video/mp4");
            v.put(MediaStore.MediaColumns.RELATIVE_PATH, "Movies/GigenLite");
            uri = getContentResolver().insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, v);
            file = getContentResolver().openFileDescriptor(uri, "rw");
            recorder.setOutputFile(file.getFileDescriptor());
        } else {
            recorder.setOutputFile(new File(getExternalFilesDir(Environment.DIRECTORY_MOVIES), name).getAbsolutePath());
        }
    }

    private void foreground() {
        Notification.Builder b;
        if (Build.VERSION.SDK_INT >= 26) {
            ((NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE))
                    .createNotificationChannel(new NotificationChannel("gigen-rec", "تسجيل الشاشة", NotificationManager.IMPORTANCE_LOW));
            b = new Notification.Builder(this, "gigen-rec");
        } else b = new Notification.Builder(this);
        PendingIntent stop = PendingIntent.getService(this, 0, new Intent(this, GigenRecordService.class).setAction(STOP),
                Build.VERSION.SDK_INT >= 23 ? PendingIntent.FLAG_IMMUTABLE : 0);
        Notification n = b.setSmallIcon(android.R.drawable.presence_video_online)
                .setContentTitle("جيرين لايت: جاري تسجيل الشاشة").setContentText("اضغط للإيقاف")
                .setContentIntent(stop).setOngoing(true).build();
        if (Build.VERSION.SDK_INT >= 29) startForeground(7, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION);
        else startForeground(7, n);
    }

    private synchronized void finishRecording(String end) {
        boolean saved = false;
        if (recording) {
            recording = false;
            try { recorder.stop(); saved = true; } catch (Exception e) { end = "error"; }
        }
        if (recorder != null) { recorder.release(); recorder = null; }
        if (display != null) { display.release(); display = null; }
        if (projection != null) { MediaProjection p = projection; projection = null; p.stop(); }
        if (file != null) { try { file.close(); } catch (Exception ignored) {} file = null; }
        if (uri != null) { if (!saved) getContentResolver().delete(uri, null, null); uri = null; }
        if (!("off".equals(end) && "error".equals(state))) state = end;   // لا نمسح حالة الخطأ
        stopForeground(true);
        stopSelf();
    }

    @Override public void onDestroy() { if (recording) finishRecording("off"); super.onDestroy(); }
}
