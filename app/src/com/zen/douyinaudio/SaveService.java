package com.zen.douyinaudio;

import android.app.Service;
import android.content.Intent;
import android.os.IBinder;

// 1.6bug59: every app now saves in its host process with pill-only
// progress (Zen: notification bar gone everywhere). This service
// is no longer started by any hook; it stays as a plain started-
// service dispatcher with NO foreground notification and NO
// result notification, so even a stale intent cannot put a
// Zen entry in the notification bar.
public class SaveService extends Service {
    private int active = 0;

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
        final boolean douyin = !xVideo && !xAudio && !ksVideo && !ksAudio
                && !biliVideo && !biliAudio;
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
                } catch (Throwable t) {
                    XLog.log("DyAudio: service job failed: " + t);
                    if (ksVideo || ksAudio) KuaishouSave.progressDone(
                            getApplicationContext(), "Zen：保存失败："
                            + Saver.shortReason(t));
                    if (douyin) Saver.progressDone(
                            getApplicationContext(), "Zen：保存失败："
                            + Saver.shortReason(t));
                    if (biliVideo || biliAudio) BiliSave.progressDone(
                            getApplicationContext(), "Zen：保存失败："
                            + Saver.shortReason(t));
                } finally {
                    boolean last;
                    synchronized (SaveService.this) {
                        active--;
                        last = active <= 0;
                    }
                    if (last) stopSelf();
                }
            }
        }, "DyAudioServiceWorker").start();
        return START_NOT_STICKY;
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
