package com.zen.douyinaudio;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.MediaStore;

import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStream;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

// Kuaishou diag, same pattern as XDiag: lines from Kuaishou's process are
// forwarded by broadcast to the module's own process (DiagReceiver,
// target="kuaishou"), which appends them to Download/ZenKuaishouDiag.txt.
public final class KuaishouDiag {
    public static final String ACTION = "com.zen.douyinaudio.DIAG";
    private static final String FILE_NAME = "ZenKuaishouDiag.txt";
    private static final Object WRITE_LOCK = new Object();

    private KuaishouDiag() {
    }

    // 1.5bug55: diag writes must NEVER run on the caller's thread.
    // The feed/QPhoto hooks fire on Kuaishou's UI/feed threads, and a
    // broadcast per line (plus the receiver's MediaStore work) was
    // stalling the feed — grey avatars, heavy lag. send() now only
    // enqueues; one daemon thread does the broadcast. Identical lines
    // within 2s are coalesced (the player calls the same getters
    // repeatedly while scrolling).
    private static final ExecutorService DIAG_EXEC = Executors.newSingleThreadExecutor(
            new java.util.concurrent.ThreadFactory() {
                @Override public Thread newThread(Runnable r) {
                    Thread t = new Thread(r, "ZenKSDiag");
                    t.setDaemon(true);
                    return t;
                }
            });
    private static volatile String lastSentLine = "";
    private static volatile long lastSentTime = 0;

    public static void send(final Context ctx, String line) {
        try {
            if (ctx == null) return;
            final String msg;
            String m0 = line == null ? "" : line;
            if (m0.length() > 2000) m0 = m0.substring(0, 2000);
            msg = m0;
            long now = System.currentTimeMillis();
            if (msg.equals(lastSentLine) && now - lastSentTime < 2000) return;
            lastSentLine = msg;
            lastSentTime = now;
            final Context app = ctx.getApplicationContext() != null
                    ? ctx.getApplicationContext() : ctx;
            DIAG_EXEC.execute(new Runnable() {
                @Override public void run() {
                    try {
                        Intent i = new Intent(ACTION);
                        i.setClassName("com.zen.douyinaudio",
                                "com.zen.douyinaudio.DiagReceiver");
                        i.addFlags(Intent.FLAG_INCLUDE_STOPPED_PACKAGES);
                        i.putExtra("line", msg);
                        i.putExtra("target", "kuaishou");
                        app.sendBroadcast(i);
                    } catch (Throwable t) {
                        XLog.log("ZenKS: diag broadcast failed: " + t);
                    }
                }
            });
        } catch (Throwable t) {
            XLog.log("ZenKS: diag send failed: " + t);
        }
    }

    public static void writeFromModule(Context ctx, String line) {
        // 1.6bug59: saves now run in the host app process (no
        // foreground service / notification). Diag lines from
        // there must go through the module receiver, which owns
        // the Download diag file; direct MediaStore append from
        // the host would fail on owner mismatch.
        try {
            if (ctx != null && !"com.zen.douyinaudio".equals(ctx.getPackageName())) {
                send(ctx, line);
                return;
            }
        } catch (Throwable ignored) {
        }
        String stamped = new SimpleDateFormat("MM-dd HH:mm:ss", Locale.US)
                .format(new Date()) + " " + (line == null ? "" : line) + "\n";
        synchronized (WRITE_LOCK) {
            if (Build.VERSION.SDK_INT >= 29) {
                try {
                    if (appendViaMediaStore(ctx, stamped)) return;
                } catch (Throwable t) {
                    XLog.log("ZenKS: diag MediaStore write failed: " + t);
                }
            }
            try {
                File dir = Environment.getExternalStoragePublicDirectory(
                        Environment.DIRECTORY_DOWNLOADS);
                if (dir != null && (dir.exists() || dir.mkdirs())) {
                    FileOutputStream fos = new FileOutputStream(
                            new File(dir, FILE_NAME), true);
                    fos.write(stamped.getBytes("UTF-8"));
                    fos.close();
                }
            } catch (Throwable t) {
                XLog.log("ZenKS: diag direct write failed: " + t);
            }
        }
    }

    private static boolean appendViaMediaStore(Context ctx, String stamped)
            throws Exception {
        ContentResolver r = ctx.getContentResolver();
        Uri collection = MediaStore.Downloads.EXTERNAL_CONTENT_URI;
        Uri existing = null;
        Cursor c = null;
        try {
            c = r.query(collection,
                    new String[]{MediaStore.Downloads._ID,
                            MediaStore.Downloads.RELATIVE_PATH},
                    MediaStore.Downloads.DISPLAY_NAME + "=?",
                    new String[]{FILE_NAME},
                    MediaStore.Downloads.DATE_MODIFIED + " DESC");
            if (c != null) {
                while (c.moveToNext()) {
                    String rel = c.getString(1);
                    if (rel == null || rel.startsWith(Environment.DIRECTORY_DOWNLOADS)) {
                        existing = Uri.withAppendedPath(collection,
                                String.valueOf(c.getLong(0)));
                        break;
                    }
                }
            }
        } finally {
            if (c != null) c.close();
        }
        if (existing != null) {
            OutputStream os = r.openOutputStream(existing, "wa");
            if (os == null) return false;
            os.write(stamped.getBytes("UTF-8"));
            os.close();
            return true;
        }
        ContentValues v = new ContentValues();
        v.put(MediaStore.Downloads.DISPLAY_NAME, FILE_NAME);
        v.put(MediaStore.Downloads.MIME_TYPE, "text/plain");
        v.put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS);
        v.put(MediaStore.Downloads.IS_PENDING, 1);
        Uri uri = r.insert(collection, v);
        if (uri == null) return false;
        OutputStream os = r.openOutputStream(uri);
        if (os == null) return false;
        os.write(stamped.getBytes("UTF-8"));
        os.close();
        ContentValues done = new ContentValues();
        done.put(MediaStore.Downloads.IS_PENDING, 0);
        r.update(uri, done, null, null);
        XLog.log("ZenKS: diag file created in Download: " + uri);
        return true;
    }
}
