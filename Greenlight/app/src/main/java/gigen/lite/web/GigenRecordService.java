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
    private volatile View recView;
    private int recW, recH, frameNo;

    /**
     * يلقى شاشة التلفزيون بنفسه: يدوّر على نوافذ التطبيق ويختار اللي على شاشة غير شاشة الجوال (Presentation).
     * لو ما لقى، يرجع للعرض اللي مرره setTarget. (يستخدم واجهة مخفية في أندرويد، فلو ما اشتغلت على جهاز معيّن يرجع للقديم.)
     */
    private static View findExternalRoot() {
        try {
            Class<?> c = Class.forName("android.view.WindowManagerGlobal");
            Object inst = c.getMethod("getInstance").invoke(null);
            String[] names = (String[]) c.getMethod("getViewRootNames").invoke(inst);
            java.lang.reflect.Method get = c.getMethod("getRootView", String.class);
            View best = null;
            for (String n : names) {
                View v = (View) get.invoke(inst, n);
                if (v == null || !v.isAttachedToWindow() || v.getWidth() <= 0 || v.getHeight() <= 0) continue;
                android.view.Display d = v.getDisplay();
                if (d != null && d.getDisplayId() != android.view.Display.DEFAULT_DISPLAY
                        && (best == null || v.getWidth() * v.getHeight() > best.getWidth() * best.getHeight())) best = v;
            }
            return best;
        } catch (Throwable t) { return null; }
    }

    /** الأولوية: شاشة التلفزيون الفعلية، ثم العرض اللي مرره التطبيق. ما نسجّل شاشة الجوال إلا لو ما فيه غيرها. */
    private View pickTarget() {
        View ext = findExternalRoot();
        if (ext != null) return ext;
        WeakReference<View> ref = target;
        View v = ref != null ? ref.get() : null;
        return (v != null && v.getWidth() > 0 && v.getHeight() > 0) ? v : null;
    }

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

        final View v = pickTarget();
        if (v == null) {
            // ما فيه شاشة خارجية موصولة/جاهزة بعد — راجع ملاحظة الربط فوق
            finishRecording("error");
            return START_NOT_STICKY;
        }

        try {
            foreground();
            recView = v;
            int w = even(v.getWidth()), h = even(v.getHeight());
            recW = w; recH = h; frameNo = 0;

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
        if (++frameNo % 90 == 0) { View p = pickTarget(); if (p != null) recView = p; }   // لو تغيّرت الشاشة نلحقها
        View v = recView;
        if (v == null || surface == null || !surface.isValid()) { finishRecording("error"); return; }
        Canvas c = null;
        try {
            // الكانفس العادي ما يرسم WebView (يطلع أبيض)، فنستخدم كانفس الهاردوير لما يكون متاح
            c = Build.VERSION.SDK_INT >= 23 ? surface.lockHardwareCanvas() : surface.lockCanvas(null);
            c.drawColor(Color.BLACK);
            int vw = v.getWidth(), vh = v.getHeight();
            if (vw > 0 && vh > 0 && (vw != recW || vh != recH)) c.scale(recW / (float) vw, recH / (float) vh);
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
