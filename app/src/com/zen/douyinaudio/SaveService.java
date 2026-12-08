package com.zen.douyinaudio;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.IBinder;

// Runs the save job in the module's own process as a foreground service, so
// switching apps or pages in Douyin cannot kill the download mid-flight.
// Results are reported by notification (reliable) plus a toast.
public class SaveService extends Service {
    private static final String CHANNEL = "dy_audio_save";
    private static final String CHANNEL_DONE = "dy_audio_done";
    private static final int FG_ID = 1001;
    private int active = 0;
    private int notifSeq = 0;
    private int notifBase = 3000;

    @Override
    public void onCreate() {
        super.onCreate();
        // Unique-ish base per service lifetime so result notification IDs never
        // collide with (and overwrite) results from a previous session.
        notifBase = 3000 + (int) (System.currentTimeMillis() % 10000) * 100;
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationManager nm =
                    (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) {
                if (nm.getNotificationChannel(CHANNEL) == null) {
                    nm.createNotificationChannel(new NotificationChannel(
                            CHANNEL, "音频保存进度", NotificationManager.IMPORTANCE_LOW));
                }
                if (nm.getNotificationChannel(CHANNEL_DONE) == null) {
                    nm.createNotificationChannel(new NotificationChannel(
                            CHANNEL_DONE, "音频保存结果", NotificationManager.IMPORTANCE_DEFAULT));
                }
            }
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        final String url = intent == null ? null : intent.getStringExtra("url");
        final boolean video = intent != null && "video".equals(intent.getStringExtra("mode"));
        if (url == null) {
            stopSelf();
            return START_NOT_STICKY;
        }
        synchronized (this) {
            active++;
        }
        try {
            startForeground(FG_ID, buildNotif("Zen", video ? "正在保存视频…" : "正在保存音频…",
                    android.R.drawable.stat_sys_download, true));
        } catch (Throwable t) {
            XLog.log("DyAudio: startForeground failed: " + t);
        }

        new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    String name = video ? Saver.runVideo(getApplicationContext(), url)
                            : Saver.run(getApplicationContext(), url);
                    if (video) DouyinDiag.writeFromModule(
                            getApplicationContext(), "video saved: " + name);
                    notifyDone(video
                                    ? (Saver.lastVideoGain > 1.01
                                            ? "视频已保存（音量已增强）" : "视频已保存")
                                    : "音频已保存", name,
                            android.R.drawable.stat_sys_download_done);
                } catch (Throwable t) {
                    XLog.log("DyAudio: service job failed: " + t);
                    if (video) DouyinDiag.writeFromModule(
                            getApplicationContext(),
                            "video save FAILED: " + t);
                    Saver.toast(getApplicationContext(), video
                            ? "视频保存失败：" + Saver.shortReason(t)
                            : "音频保存失败，看LSPosed日志");
                    notifyDone(video ? "视频保存失败" : "音频保存失败", String.valueOf(t),
                            android.R.drawable.stat_notify_error);
                } finally {
                    boolean last;
                    synchronized (SaveService.this) {
                        active--;
                        last = active <= 0;
                    }
                    if (last) {
                        try {
                            stopForeground(true);
                        } catch (Throwable ignored) {
                        }
                        stopSelf();
                    }
                }
            }
        }, "DyAudioServiceWorker").start();
        return START_STICKY;
    }

    private Notification buildNotif(String title, String text, int icon, boolean ongoing) {
        return buildNotifOn(CHANNEL, title, text, icon, ongoing);
    }

    private Notification buildNotifOn(String channel, String title, String text,
                                      int icon, boolean ongoing) {
        Notification.Builder b = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(this, channel)
                : new Notification.Builder(this);
        b.setSmallIcon(icon)
                .setContentTitle(title)
                .setContentText(text)
                .setOngoing(ongoing)
                .setAutoCancel(!ongoing);
        return b.build();
    }

    private void notifyDone(String title, String text, int icon) {
        try {
            NotificationManager nm =
                    (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) {
                int id;
                synchronized (this) {
                    id = notifBase + (++notifSeq);
                }
                nm.notify(id, buildNotifOn(CHANNEL_DONE, title, text, icon, false));
            }
        } catch (Throwable ignored) {
        }
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
