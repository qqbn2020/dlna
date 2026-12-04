package com.tvcast.phone;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.os.Build;
import android.os.IBinder;
import android.util.DisplayMetrics;
import android.util.Log;
import android.view.WindowManager;

/**
 * 录屏前台服务：持有 MediaProjection，启动 MirrorClient 推流。
 * 注意顺序：API 34 要求先 startForeground(MEDIA_PROJECTION) 再 createProjection。
 */
public class ProjectionService extends Service {

    private static final String TAG = "ProjectionService";
    private static final String CHANNEL_ID = "tvcast_mirror";
    private static final int NOTIFICATION_ID = 2001;

    public static final String EXTRA_RESULT_CODE = "result_code";
    public static final String EXTRA_RESULT_DATA = "result_data";
    public static final String EXTRA_HOST = "host";
    public static final String ACTION_STOP = "com.tvcast.phone.STOP";
    public static final String ACTION_PAUSE = "com.tvcast.phone.PAUSE";
    public static final String ACTION_RESUME = "com.tvcast.phone.RESUME";

    private MediaProjection projection;
    private MirrorClient client;

    private final MirrorClient.Listener clientListener = new MirrorClient.Listener() {
        @Override
        public void onConnected() {
            MainActivity.notifyStatus("正在投屏到电视");
        }

        @Override
        public void onError(String message) {
            MainActivity.notifyStatus("投屏出错: " + message);
        }

        @Override
        public void onDisconnected() {
            MainActivity.notifyStatus("投屏已断开");
            stopSelf();
        }
    };

    @Override
    public IBinder onBind(Intent intent) { return null; }

    @Override
    public void onCreate() {
        super.onCreate();
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (Build.VERSION.SDK_INT >= 26 && nm.getNotificationChannel(CHANNEL_ID) == null) {
            NotificationChannel ch = new NotificationChannel(CHANNEL_ID, "屏幕镜像", NotificationManager.IMPORTANCE_LOW);
            ch.setShowBadge(false);
            nm.createNotificationChannel(ch);
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && ACTION_STOP.equals(intent.getAction())) {
            if (client != null) client.stop();
            stopSelf();
            return START_NOT_STICKY;
        }
        if (intent != null && ACTION_PAUSE.equals(intent.getAction())) {
            if (client != null) client.pause();
            return START_STICKY;
        }
        if (intent != null && ACTION_RESUME.equals(intent.getAction())) {
            if (client != null) client.resume();
            return START_STICKY;
        }

        // 先进入前台（API 34 必须在 createProjection 之前）
        startForegroundCompat("正在投屏屏幕到电视");

        int resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, -1);
        Intent resultData = intent.getParcelableExtra(EXTRA_RESULT_DATA);
        String host = intent.getStringExtra(EXTRA_HOST);
        if (host == null || host.isEmpty() || resultData == null) {
            MainActivity.notifyStatus("参数缺失，无法投屏");
            stopSelf();
            return START_NOT_STICKY;
        }

        MediaProjectionManager mpm = (MediaProjectionManager) getSystemService(MEDIA_PROJECTION_SERVICE);
        try {
            projection = mpm.getMediaProjection(resultCode, resultData);
        } catch (Exception e) {
            Log.e(TAG, "获取 MediaProjection 失败", e);
            MainActivity.notifyStatus("录屏授权失败");
            stopSelf();
            return START_NOT_STICKY;
        }
        if (projection == null) {
            MainActivity.notifyStatus("录屏授权失败");
            stopSelf();
            return START_NOT_STICKY;
        }

        DisplayMetrics dm = new DisplayMetrics();
        WindowManager wm = (WindowManager) getSystemService(WINDOW_SERVICE);
        wm.getDefaultDisplay().getRealMetrics(dm);
        // 限制最大边 1280，宽高取偶（编码器要求）
        int w = dm.widthPixels, h = dm.heightPixels;
        float scale = Math.min(1f, 1280f / Math.max(w, h));
        w = Math.max(2, (int) (w * scale) / 2 * 2);
        h = Math.max(2, (int) (h * scale) / 2 * 2);

        client = new MirrorClient(host, projection, w, h, dm.densityDpi, clientListener);
        client.start();
        updateNotification("正在投屏到 " + host);
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        if (client != null) client.stop();
        client = null;
        super.onDestroy();
    }

    // ---------------- notification ----------------

    private void startForegroundCompat(String text) {
        startForeground(NOTIFICATION_ID, buildNotification(text));
    }

    private void updateNotification(String text) {
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        nm.notify(NOTIFICATION_ID, buildNotification(text));
    }

    private Notification buildNotification(String text) {
        PendingIntent pi = PendingIntent.getActivity(this, 0,
                new Intent(this, MainActivity.class),
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        PendingIntent stopPi = PendingIntent.getService(this, 1,
                new Intent(this, ProjectionService.class).setAction(ACTION_STOP),
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        Notification.Builder b;
        if (Build.VERSION.SDK_INT >= 26) {
            b = new Notification.Builder(this, CHANNEL_ID);
        } else {
            b = new Notification.Builder(this);
        }
        b.setSmallIcon(android.R.drawable.ic_menu_share)
                .setContentTitle("TVCast 镜像投屏")
                .setContentText(text)
                .setContentIntent(pi)
                .addAction(new Notification.Action(
                        android.R.drawable.ic_menu_close_clear_cancel, "停止", stopPi))
                .setOngoing(true);
        return b.build();
    }
}
