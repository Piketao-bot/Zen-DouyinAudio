package com.zen.douyinaudio;

import android.app.Activity;
import android.content.ComponentName;
import android.content.pm.PackageManager;
import android.os.Bundle;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

// The module's only screen. Being launched once takes the app out of
// Android's "stopped" state so Douyin can start SaveService. It also offers
// hiding the launcher icon (disables the launcher alias component).
public class MainActivity extends Activity {
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setGravity(Gravity.CENTER);
        root.setPadding(48, 48, 48, 48);

        TextView tv = new TextView(this);
        tv.setText("Zen 已激活 ✓\n\n保存服务已就绪。\n去抖音里复制任意视频链接，音频会自动保存到「音乐 / DouyinAudio」。");
        tv.setTextSize(17);
        tv.setGravity(Gravity.CENTER);
        root.addView(tv);

        Button hide = new Button(this);
        hide.setText("隐藏桌面图标");
        hide.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                try {
                    getPackageManager().setComponentEnabledSetting(
                            new ComponentName(MainActivity.this,
                                    "com.zen.douyinaudio.LauncherAlias2"),
                            PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
                            PackageManager.DONT_KILL_APP);
                    Toast.makeText(MainActivity.this,
                            "图标已隐藏，桌面上不再显示 Zen", Toast.LENGTH_LONG).show();
                } catch (Throwable t) {
                    Toast.makeText(MainActivity.this,
                            "隐藏失败：" + t, Toast.LENGTH_LONG).show();
                }
            }
        });
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.topMargin = 64;
        root.addView(hide, lp);

        TextView note = new TextView(this);
        note.setText("隐藏后如果想让图标回来，跟 Muse 说一声，发个新版就能恢复。");
        note.setTextSize(13);
        note.setGravity(Gravity.CENTER);
        root.addView(note, lp);

        setContentView(root);
    }
}
