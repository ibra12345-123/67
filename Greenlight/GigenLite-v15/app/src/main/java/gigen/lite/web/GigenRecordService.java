package gigen.lite.web;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.ContentValues;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.MediaRecorder;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.os.IBinder;
import android.os.ParcelFileDescriptor;
import android.provider.MediaStore;
import android.webkit.WebView;

import java.io.File;
import java.io.FileDescriptor;
import java.io.FileOutputStream;

public class GigenRecordService extends Service {
    public static volatile String state = "off";
    public static final String START = "gigen.record.START";
    public static final String STOP = "gigen.record.STOP";
    public static final String EXTRA_RESULT_CODE = "resultCode";
    public static final String EXTRA_RESULT_DATA = "resultData";
    private static final String CHANNEL = "gigen_screen_recording";

    private MediaProjection projection;
    private VirtualDisplay virtualDisplay;
    private MediaRecorder recorder;
    private Uri outputUri;
    private File legacyFile;
    private FileDescriptor outputDescriptor;
    private ParcelFileDescriptor outputPfd;
    private static volatile WebView targetWebView;

    public static void setTarget(WebView view) {
        targetWebView = view;
    }

    @Override
    public void onCreate() {
        super.onCreate();
        createChannel();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null) {
            stopSelf();
            return START_NOT_STICKY;
        }
        if (STOP.equals(intent.getAction())) {
            stopRecording();
            return START_NOT_STICKY;
        }
        if (START.equals(intent.getAction())) {
            startForegroundCompat();
            startRecording(intent);
        }
        return START_NOT_STICKY;
    }

    private void startForegroundCompat() {
        Notification notification = buildNotification();
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(7202, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION);
        } else {
            startForeground(7202, notification);
        }
    }

    private Notification buildNotification() {
        if (Build.VERSION.SDK_INT >= 26) {
            return new Notification.Builder(this, CHANNEL)
                    .setContentTitle("Gigen Lite")
                    .setContentText("تسجيل الشاشة قيد التشغيل")
                    .setSmallIcon(android.R.drawable.presence_video_online)
                    .setOngoing(true)
                    .build();
        }
        return new Notification.Builder(this)
                .setContentTitle("Gigen Lite")
                .setContentText("تسجيل الشاشة قيد التشغيل")
                .setSmallIcon(android.R.drawable.presence_video_online)
                .setOngoing(true)
                .build();
    }

    private void createChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationChannel channel = new NotificationChannel(
                    CHANNEL, "تسجيل الشاشة", NotificationManager.IMPORTANCE_LOW);
            NotificationManager manager = getSystemService(NotificationManager.class);
            if (manager != null) manager.createNotificationChannel(channel);
        }
    }

    private void startRecording(Intent intent) {
        try {
            int resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, 0);
            Intent data = intent.getParcelableExtra(EXTRA_RESULT_DATA);
            if (data == null) throw new IllegalStateException("Missing screen capture consent");

            MediaProjectionManager manager =
                    (MediaProjectionManager) getSystemService(MEDIA_PROJECTION_SERVICE);
            projection = manager.getMediaProjection(resultCode, data);
            if (projection == null) throw new IllegalStateException("MediaProjection unavailable");

            int width = getResources().getDisplayMetrics().widthPixels;
            int height = getResources().getDisplayMetrics().heightPixels;
            int density = getResources().getDisplayMetrics().densityDpi;
            width = Math.max(2, width - (width % 2));
            height = Math.max(2, height - (height % 2));

            prepareOutput();
            recorder = Build.VERSION.SDK_INT >= 31 ? new MediaRecorder(this) : new MediaRecorder();
            recorder.setVideoSource(MediaRecorder.VideoSource.SURFACE);
            recorder.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4);
            if (outputDescriptor != null) recorder.setOutputFile(outputDescriptor);
            else recorder.setOutputFile(legacyFile.getAbsolutePath());
            recorder.setVideoEncoder(MediaRecorder.VideoEncoder.H264);
            recorder.setVideoSize(width, height);
            recorder.setVideoFrameRate(30);
            recorder.setVideoEncodingBitRate(5 * 1000 * 1000);
            recorder.prepare();

            projection.registerCallback(new MediaProjection.Callback() {
                @Override public void onStop() { stopRecording(); }
            }, null);

            virtualDisplay = projection.createVirtualDisplay(
                    "GigenLiteScreen", width, height, density,
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                    recorder.getSurface(), null, null);
            recorder.start();
            state = "on";
        } catch (Exception e) {
            state = "error";
            releaseResources();
            stopForeground(true);
            stopSelf();
        }
    }

    private void prepareOutput() throws Exception {
        String name = "GigenLite_" + System.currentTimeMillis() + ".mp4";
        if (Build.VERSION.SDK_INT >= 29) {
            ContentValues values = new ContentValues();
            values.put(MediaStore.Video.Media.DISPLAY_NAME, name);
            values.put(MediaStore.Video.Media.MIME_TYPE, "video/mp4");
            values.put(MediaStore.Video.Media.RELATIVE_PATH,
                    Environment.DIRECTORY_MOVIES + "/GigenLite");
            values.put(MediaStore.Video.Media.IS_PENDING, 1);
            outputUri = getContentResolver().insert(
                    MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values);
            if (outputUri == null) throw new IllegalStateException("Cannot create recording");
            outputPfd = getContentResolver().openFileDescriptor(outputUri, "w");
            if (outputPfd == null) throw new IllegalStateException("Cannot open recording output");
            outputDescriptor = outputPfd.getFileDescriptor();
        } else {
            File dir = new File(getExternalFilesDir(Environment.DIRECTORY_MOVIES), "GigenLite");
            if (!dir.exists() && !dir.mkdirs()) throw new IllegalStateException("Cannot create output folder");
            legacyFile = new File(dir, name);
        }
    }

    private void stopRecording() {
        if ("off".equals(state) && recorder == null && projection == null) {
            stopSelf();
            return;
        }
        try {
            if (recorder != null) recorder.stop();
        } catch (Exception ignored) {
            state = "error";
        }
        releaseResources();
        if (outputUri != null) {
            ContentValues values = new ContentValues();
            values.put(MediaStore.Video.Media.IS_PENDING, 0);
            try { getContentResolver().update(outputUri, values, null, null); } catch (Exception ignored) {}
        }
        if (!"error".equals(state)) state = "off";
        stopForeground(true);
        stopSelf();
    }

    private void releaseResources() {
        if (virtualDisplay != null) {
            try { virtualDisplay.release(); } catch (Exception ignored) {}
            virtualDisplay = null;
        }
        if (recorder != null) {
            try { recorder.reset(); } catch (Exception ignored) {}
            try { recorder.release(); } catch (Exception ignored) {}
            recorder = null;
        }
        if (projection != null) {
            MediaProjection oldProjection = projection;
            projection = null;
            try { oldProjection.stop(); } catch (Exception ignored) {}
        }
        if (outputPfd != null) {
            try { outputPfd.close(); } catch (Exception ignored) {}
            outputPfd = null;
            outputDescriptor = null;
        }
    }

    @Override
    public void onDestroy() {
        releaseResources();
        if (!"error".equals(state)) state = "off";
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) { return null; }
}
