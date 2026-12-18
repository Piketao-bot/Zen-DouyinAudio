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

// TEST 1.3-test4: diag lines originate in Douyin's process, where public
// Download is not writable under scoped storage and Zen could not find the
// app-specific file either. So lines are forwarded by explicit broadcast to
// the module's own process (DiagReceiver), which appends them to
// Download/ZenDouyinDiag.txt through MediaStore Downloads (Android 10+).
// No Xposed APIs here: this class runs in both processes.
public final class DouyinDiag {
    public static final String ACTION = "com.zen.douyinaudio.DIAG";
    private static final String FILE_NAME = "ZenDouyinDiag.txt";
    private static final Object WRITE_LOCK = new Object();

    private DouyinDiag() {
    }

    // Called from Douyin's process: hand the line to the module app.
    public static void send(Context ctx, String line) {
        try {
            Intent i = new Intent(ACTION);
            i.setClassName("com.zen.douyinaudio", "com.zen.douyinaudio.DiagReceiver");
            i.addFlags(Intent.FLAG_INCLUDE_STOPPED_PACKAGES);
            String msg = line == null ? "" : line;
            if (msg.length() > 2000) msg = msg.substring(0, 2000);
            i.putExtra("line", msg);
            ctx.sendBroadcast(i);
        } catch (Throwable t) {
            XLog.log("DyVideo: diag broadcast failed: " + t);
        }
    }

    // Called in the module's own process (DiagReceiver / SaveService):
    // append one timestamped line to Download/ZenDouyinDiag.txt, creating
    // the file on first use.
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
                    XLog.log("DyVideo: diag MediaStore write failed: " + t);
                }
            }
            // Pre-Android-10 / fallback: direct public Download file.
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
                XLog.log("DyVideo: diag direct write failed: " + t);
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
        XLog.log("DyVideo: diag file created in Download: " + uri);
        return true;
    }
}
