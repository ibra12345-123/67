package gigen.lite.web;

import android.app.*;
import android.content.*;
import android.content.pm.ServiceInfo;
import android.graphics.Canvas;
import android.graphics.Color;
import android.media.MediaRecorder;
import android.net.Uri;
import android.os.*;
import android.provider.MediaStore;
import android.view.Choreographer;
import android.view.Surface;
import android.view.View;

import java.io.File;
import java.lang.ref.WeakReference;

/**
 * يسجّل فيديو (مع صوت المايكروفون) من الشاشة الفعلية المبثوثة على التلفزيون (HDMI)،
 * وليس من شاشة الجوال/يد التحكم كما كان سابقاً.
 *
 * التصحيح: التسجيل القديم كان يستخدم MediaProjection، وهذا في أندرويد يلتقط
 * دائماً "الشاشة الافتراضية" (default display) أي شاشة الجوال نفسها — وبما أن
 * جيرين لايت يعرض يد التحكم/الواجهة على شاشة الجوال ومحتوى اللعبة الفعلي على
 * شاشة خارجية منفصلة (Presentation عبر HDMI)، كان التسجيل يلتقط الشاشة الخطأ.
 *
 * الحل هنا: نرسم الـ View الجذر لشاشة العرض الخارجية (Presentation) مباشرة على
 * سطح MediaRecorder في كل إطار (Choreographer)، بدل الاعتماد على MediaProjection.
 * هذا ما يحتاج إذن "تسجيل الشاشة" نهائياً — فقط إذن المايكروفون للصوت.
 *
 * ************ نقطة ربط مطلوبة من المطور (ملف غير موجود بهذه الحزمة) ************
 * داخل كود شاشة العرض الخارجية (الكلاس اللي يرث Presentation ويعرض WebView اللعبة
 * على شاشة الـHDMI)، أضف سطر واحد بعد ما تصير الواجهة جاهزة ومقاسها معروف:
 *
 *     GigenRecordService.setTarget(getWindow().getDecorView());
 *     // أو مرّر الـ View المحدد اللي فيه الـ WebView/الـ canvas لو حاب تقتصر عليه بس
 *
 * بدون هذا السطر، الخدمة ما تلقى شي ترسمه وتوقف التسجيل فوراً بحالة "error".
 * *******************************************************************************
 */
public class GigenRecordService extends Service {
    public static volatile String state = "off";
    static final String STOP = "gigen.lite.web.STOP";

    private static volatile WeakReference<View> target;

    /** ناديها من شاشة العرض الخارجية (Presentation) عند إنشائها أو تغيّر محتواها. */
    public static void setTarget(View v) { target = v == null ? null : new WeakReference<>(v); }

    private MediaRecorder recorder;
    private Surface surface;
    private ParcelFileDescriptor pfd;
    private Uri uri;
    private String legacyPath;
    private volatile boolean recording;

    private final Choreographer.FrameCallback loop = new Choreographer.FrameCallback() {
        @Override public void doFrame(long frameTimeNanos) {
            if (!recording) return;
            drawFrame();
            Choreographer.getInstance().postFrameCallback(this);
        }
    };

    @Override public IBinder onBind(Intent i) { return null; }

    @Override public int onStartCommand(Intent intent, int flags, int id) {
        if (intent != null && STOP.equals(intent.getAction())) { finishRecording("off"); return START_NOT_STICKY; }
        if (recording) return START_NOT_STICKY;

        WeakReference<View> ref = target;
        final View v = ref != null ? ref.get() : null;
        if (v == null || v.getWidth() <= 0 || v.getHeight() <= 0) {
            // ما فيه شاشة خارجية موصولة/جاهزة بعد — راجع ملاحظة الربط فوق
            finishRecording("error");
            return START_NOT_STICKY;
        }

        try {
            foreground();
            int w = even(v.getWidth()), h = even(v.getHeight());

            recorder = new MediaRecorder();
            boolean withMic = true;
            try { recorder.setAudioSource(MediaRecorder.AudioSource.MIC); }
            catch (Exception noMic) { withMic = false; }
            recorder.setVideoSource(MediaRecorder.VideoSource.SURFACE);
            recorder.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4);
            if (withMic) recorder.setAudioEncoder(MediaRecorder.AudioEncoder.AAC);
            recorder.setVideoEncoder(MediaRecorder.VideoEncoder.H264);
            recorder.setVideoSize(w, h);
            recorder.setVideoFrameRate(30);
            recorder.setVideoEncodingBitRate(8_000_000);
            if (withMic) { recorder.setAudioEncodingBitRate(128_000); recorder.setAudioSamplingRate(44100); }
            openOutput("gigen-" + System.currentTimeMillis() + ".mp4");
            recorder.prepare();
            surface = recorder.getSurface();
            recorder.start();
            recording = true;
            state = "on";
            Choreographer.getInstance().postFrameCallback(loop);
        } catch (Exception e) {
            finishRecording("error");
        }
        return START_NOT_STICKY;
    }

    private void drawFrame() {
        View v = target != null ? target.get() : null;
        if (v == null || surface == null || !surface.isValid()) { finishRecording("error"); return; }
        Canvas c = null;
        try {
            c = surface.lockCanvas(null);
            c.drawColor(Color.BLACK);
            v.draw(c);
        } catch (Exception ignored) {
        } finally {
            if (c != null) try { surface.unlockCanvasAndPost(c); } catch (Exception ignored) {}
        }
    }

    private static int even(int n) { return n - (n % 2); }

    private void openOutput(String name) throws Exception {
        if (Build.VERSION.SDK_INT >= 29) {
            ContentValues v = new ContentValues();
            v.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
            v.put(MediaStore.MediaColumns.MIME_TYPE, "video/mp4");
            v.put(MediaStore.MediaColumns.RELATIVE_PATH, "Movies/GigenLite");
            uri = getContentResolver().insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, v);
            pfd = getContentResolver().openFileDescriptor(uri, "rw");
            recorder.setOutputFile(pfd.getFileDescriptor());
        } else {
            legacyPath = new File(getExternalFilesDir(Environment.DIRECTORY_MOVIES), name).getAbsolutePath();
            recorder.setOutputFile(legacyPath);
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
        if (Build.VERSION.SDK_INT >= 29) startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE);
        else startForeground(1, n);
    }

    private void finishRecording(String finalState) {
        boolean wasRecording = recording;
        recording = false;
        try { Choreographer.getInstance().removeFrameCallback(loop); } catch (Exception ignored) {}
        boolean saved = false;
        try { if (recorder != null) { if (wasRecording) { recorder.stop(); saved = true; } recorder.release(); } }
        catch (Exception e) { try { if (recorder != null) recorder.release(); } catch (Exception ignored) {} }
        recorder = null;
        try { if (surface != null) surface.release(); } catch (Exception ignored) {}
        surface = null;
        try { if (pfd != null) pfd.close(); } catch (Exception ignored) {}
        pfd = null;
        // تثبيت الملف: أندرويد 10+ يظهر في المعرض تلقائياً؛ الأقدم نمرره على الماسح. وإذا فشل الإيقاف (تسجيل أقصر من لحظة) نحذف الملف الفارغ.
        try {
            if (uri != null && !saved) getContentResolver().delete(uri, null, null);
            else if (legacyPath != null && saved) android.media.MediaScannerConnection.scanFile(this, new String[]{legacyPath}, new String[]{"video/mp4"}, null);
            else if (legacyPath != null) new File(legacyPath).delete();
        } catch (Exception ignored) {}
        uri = null; legacyPath = null;
        state = (saved || finalState.equals("off")) && !finalState.equals("error") ? "off" : finalState;
        try { stopForeground(true); } catch (Exception ignored) {}
        stopSelf();
    }

    @Override public void onDestroy() {
        if (recording) finishRecording("off");
        super.onDestroy();
    }
}
