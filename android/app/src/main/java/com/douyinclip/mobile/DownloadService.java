package com.douyinclip.mobile;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.IBinder;
import java.io.File;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/** A visible, cancellable download keeps running when the activity leaves the foreground. */
public final class DownloadService extends Service {
    public static final String ACTION_START = "com.douyinclip.mobile.DOWNLOAD";
    public static final String ACTION_CANCEL = "com.douyinclip.mobile.CANCEL";
    public static final String ACTION_STATUS = "com.douyinclip.mobile.STATUS";
    private static final String CHANNEL = "video-downloads";
    private static final int NOTIFICATION_ID = 41;
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final AtomicBoolean cancelled = new AtomicBoolean();
    private volatile DouyinExtractor extractor;
    private long lastNotificationAt;
    private NotificationManager notifications;
    public static final class Status {
        public final boolean busy;
        public final String message, title, savedUri;
        public final long done, total;
        Status(boolean busy, String message, String title, String savedUri, long done, long total) {
            this.busy = busy; this.message = message; this.title = title; this.savedUri = savedUri; this.done = done; this.total = total;
        }
    }
    private static volatile Status status = new Status(false, "粘贴分享链接，保存喜欢的视频。", "", "", 0, 0);
    public static Status current() { return status; }

    @Override public void onCreate() {
        super.onCreate();
        notifications = getSystemService(NotificationManager.class);
        notifications.createNotificationChannel(new NotificationChannel(CHANNEL, "视频下载", NotificationManager.IMPORTANCE_LOW));
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null) { stopSelf(); return START_NOT_STICKY; }
        if (ACTION_CANCEL.equals(intent.getAction())) {
            cancelled.set(true);
            DouyinExtractor active = extractor;
            if (active != null) active.cancel();
            if (!status.busy) stopSelf();
            else update(true, "正在取消…", status.title, "", status.done, status.total);
            return START_NOT_STICKY;
        }
        if (status.busy) { sendBroadcast(new Intent(ACTION_STATUS).setPackage(getPackageName())); return START_NOT_STICKY; }
        String share = intent.getStringExtra("share_text");
        if (share == null || share.trim().isEmpty() || share.length() > 32768) { stopSelf(); return START_NOT_STICKY; }
        cancelled.set(false);
        status = new Status(true, "正在识别分享链接…", "", "", 0, 0);
        startForeground(NOTIFICATION_ID, notification(status), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
        update(true, status.message, "", "", 0, 0);
        worker.execute(() -> download(share));
        return START_NOT_STICKY;
    }

    private void download(String share) {
        File temporary = null;
        String title = "";
        try {
            temporary = File.createTempFile("douyinclip-", ".part", getCacheDir());
            extractor = new DouyinExtractor(new DouyinExtractor.Events() {
                @Override public void onStatus(String message) { update(true, message, status.title, "", status.done, status.total); }
                @Override public void onProgress(long done, long total) { update(true, "正在下载…", status.title, "", done, total); }
            });
            if (cancelled.get()) throw new java.io.IOException("任务已取消。");
            DouyinExtractor.VideoInfo info = extractor.resolve(share);
            title = info.title;
            update(true, "正在下载视频…", title, "", 0, 0);
            if (cancelled.get()) throw new java.io.IOException("任务已取消。");
            extractor.download(info, temporary);
            if (cancelled.get()) throw new java.io.IOException("任务已取消。");
            update(true, "正在保存到手机…", title, "", temporary.length(), temporary.length());
            LibraryStore.Item item = new LibraryStore(this).publish(temporary, info, cancelled::get);
            update(false, "下载完成，已保存到 Download/DouyinClip。", title, item.uri, item.size, item.size);
        } catch (Exception error) {
            String message = cancelled.get() ? "任务已取消，可以重新开始。" : friendly(error);
            update(false, message, title, "", 0, 0);
        } finally {
            extractor = null;
            if (temporary != null) temporary.delete();
            stopForeground(STOP_FOREGROUND_REMOVE);
            stopSelf();
        }
    }

    private static String friendly(Exception error) {
        String value = error.getMessage();
        if (value != null && value.length() <= 260 && !value.contains("http") && value.matches(".*[\\u4e00-\\u9fff].*")) return value;
        return "暂时无法完成下载。请检查网络、视频是否公开，以及手机存储空间。";
    }

    private void update(boolean busy, String message, String title, String uri, long done, long total) {
        status = new Status(busy, message, title, uri, done, total);
        sendBroadcast(new Intent(ACTION_STATUS).setPackage(getPackageName()));
        long now = android.os.SystemClock.elapsedRealtime();
        if (busy && now - lastNotificationAt > 350) {
            lastNotificationAt = now;
            notifications.notify(NOTIFICATION_ID, notification(status));
        }
    }

    private Notification notification(Status state) {
        Intent open = new Intent(this, MainActivity.class).putExtra("open_download", true)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent content = PendingIntent.getActivity(this, 0, open, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        PendingIntent cancel = PendingIntent.getService(this, 1, new Intent(this, DownloadService.class).setAction(ACTION_CANCEL),
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        Notification.Builder builder = new Notification.Builder(this, CHANNEL).setSmallIcon(R.drawable.ic_notification)
                .setContentTitle(state.title.isEmpty() ? "DouyinClip 视频下载" : state.title).setContentText(state.message)
                .setContentIntent(content).setOngoing(true).setOnlyAlertOnce(true).setCategory(Notification.CATEGORY_PROGRESS)
                .addAction(new Notification.Action.Builder(null, "取消", cancel).build());
        if (state.total > 0) builder.setProgress(1000, (int)Math.min(1000, state.done * 1000 / state.total), false);
        else builder.setProgress(0, 0, true);
        return builder.build();
    }

    @Override public void onTimeout(int startId, int foregroundServiceType) {
        cancelled.set(true);
        DouyinExtractor active = extractor;
        if (active != null) active.cancel();
        update(false, "下载时间过长，任务已停止，请重新尝试。", status.title, "", 0, 0);
        stopForeground(STOP_FOREGROUND_REMOVE);
        stopSelf();
    }
    @Override public IBinder onBind(Intent intent) { return null; }
    @Override public void onDestroy() {
        cancelled.set(true);
        DouyinExtractor active = extractor;
        if (active != null) active.cancel();
        worker.shutdownNow();
        super.onDestroy();
    }
}
