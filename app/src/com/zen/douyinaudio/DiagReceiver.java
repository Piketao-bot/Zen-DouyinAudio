package com.zen.douyinaudio;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

// TEST 1.3-test4: receives diag lines from Douyin's process and writes them
// from the module's own process to Download/ZenDouyinDiag.txt (MediaStore),
// where Zen can actually find the file.
public class DiagReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(final Context context, Intent intent) {
        if (intent == null) return;
        final String line = intent.getStringExtra("line");
        if (line == null) return;
        final PendingResult pending = goAsync();
        final Context app = context.getApplicationContext();
        new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    DouyinDiag.writeFromModule(app, line);
                } catch (Throwable t) {
                    XLog.log("DyVideo: diag receiver write failed: " + t);
                } finally {
                    if (pending != null) pending.finish();
                }
            }
        }, "DyDiagWriter").start();
    }
}
