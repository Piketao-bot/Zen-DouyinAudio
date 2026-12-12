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
        final boolean xVideo = intent != null && "x_video".equals(intent.getStringExtra("mode"));
        final boolean xAudio = intent != null && "x_audio".equals(intent.getStringExtra("mode"));
        final boolean ksVideo = intent != null && "ks_video".equals(intent.getStringExtra("mode"));
        final boolean ksAudio = intent != null && "ks_audio".equals(intent.getStringExtra("mode"));
        final boolean biliVideo = intent != null && "bili_video".equals(intent.getStringExtra("mode"));
        final boolean biliAudio = intent != null && "bili_audio".equals(intent.getStringExtra("mode"));
        if (url == null && !ksVideo && !ksAudio && !biliVideo && !biliAudio) {
            stopSelf();
            return START_NOT_STICKY;
        }
        synchronized (this) {
            active++;
        }
        try {
            startForeground(FG_ID, buildNotif("Zen", (video || xVideo || ksVideo || biliVideo) ? "正在保存视频…" : "正在保存音频…",
                    android.R.drawable.stat_sys_download, true));
        } catch (Throwable t) {
            XLog.log("DyAudio: startForeground failed: " + t);
        }

        new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    String name = xAudio ? XSave.runAudio(getApplicationContext(), url)
                            : xVideo ? XSave.run(getApplicationContext(), url)
                            : (biliAudio || biliVideo) ? BiliSave.run(getApplicationContext(),
                                    intent.getStringExtra("bvid"),
                                    intent.getStringExtra("aid"),
                                    url != null && url.length() > 0 ? url : null,
                                    intent.getIntExtra("page", 1),
                                    biliAudio ? "bili_audio" : "bili_video",
                                    intent.getLongExtra("hookDt", -1),
                                    intent.getStringExtra("cookie"))
                            : (ksAudio || ksVideo) ? KuaishouSave.run(getApplicationContext(),
                                    intent.getStringExtra("photoId"),
                                    intent.getStringExtra("videoUrl"),
                                    intent.getStringExtra("audioUrl"), url,
                                    ksAudio ? "ks_audio" : "ks_video",
                                    intent.getLongExtra("hookDt", -1))
                            : video ? Saver.runCopy(getApplicationContext(), url)
                            : Saver.run(getApplicationContext(), url);
                    if (video) DouyinDiag.writeFromModule(
                            getApplicationContext(), "video saved: " + name);
                    if (ksVideo || ksAudio) KuaishouDiag.writeFromModule(
                            getApplicationContext(), "saved: " + name);
                    if (biliVideo || biliAudio) BiliDiag.writeFromModule(
                            getApplicationContext(), "saved: " + name);
                    notifyDone((video && Saver.lastCopyWasAudio)
                                    ? "音频已保存"
                                    : (video || xVideo || ksVideo || biliVideo)
                                    ? (Saver.lastVideoGain > 1.01
                                            ? "视频已保存（音量已增强）" : "视频已保存")
                                    : "音频已保存", name,
                            android.R.drawable.stat_sys_download_done);
                } catch (Throwable t) {
                    XLog.log("DyAudio: service job failed: " + t);
                    if (video) DouyinDiag.writeFromModule(
                            getApplicationContext(),
                            "video save FAILED: " + t);
                    if (ksVideo || ksAudio) KuaishouDiag.writeFromModule(
                            getApplicationContext(), "save FAILED: " + t);
                    if (biliVideo || biliAudio) BiliDiag.writeFromModule(
                            getApplicationContext(), "save FAILED: " + t);
                    Saver.toast(getApplicationContext(), (video || xVideo || ksVideo || biliVideo)
                            ? "视频保存失败：" + Saver.shortReason(t)
                            : "音频保存失败：" + Saver.shortReason(t));
                    notifyDone((video || xVideo || ksVideo || biliVideo) ? "视频保存失败" : "音频保存失败", String.valueOf(t),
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
