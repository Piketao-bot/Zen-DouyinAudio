package com.zen.douyinaudio;

import android.app.Application;
import android.app.Dialog;
import android.content.ClipData;
import android.content.Context;
import android.content.Intent;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.accessibility.AccessibilityNodeInfo;
import android.widget.TextView;
import android.widget.Toast;

import java.lang.reflect.Field;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

// X （小蓝鸟） 12.50.0-prod.01, 1.5bug1: video save only.
// A 保存视频 button is added in the blank right side of the
// 复制视频链接 row (original entry untouched). Tapping it clicks the
// original row, which copies the status/video link; the clipboard
// hook below turns that exact copied link into a save job.
// Deterministic binding:
// the copied URL carries status id + video index, no capture guessing.
final class XHook {
    private static final String TAG = "ZenX: ";
    private static final Pattern STATUS_URL = Pattern.compile(
            "(?:x\\.com|twitter\\.com)/[^/\\s]+/status/(\\d+)(?:/video/(\\d+))?");
    private static volatile long pendingUntil = 0;
    private static volatile boolean audioPending = false;
    private static volatile long menuUntil = 0;
    private static volatile boolean syntheticTap = false;
    private static volatile long lastTrigger = 0;
    private static volatile String lastUrl = "";
    private static int adTexts, adCds;

    static void init(XC_LoadPackage.LoadPackageParam lpparam) {
        if (!lpparam.packageName.equals(lpparam.processName)) return;
        XposedBridge.log(TAG + "loaded 1.5");
        hookMenuButton();
        hookDataAdBlock(lpparam);
        hookImmersive(lpparam);
        hookDialogOverlay();
        hookClipboard(lpparam);
        hookToast();
    }




    private static Object fieldVal(Object o, String n) throws Exception { Field f=o.getClass().getDeclaredField(n); f.setAccessible(true); return f.get(o); }
    private static void hookImmersive(XC_LoadPackage.LoadPackageParam lp) {
        try {
            Class<?> cls=Class.forName("com.x.video.tab.k0", false, lp.classLoader);
            Class<?> ev=Class.forName("com.x.video.tab.c9", false, lp.classLoader);
            XposedHelpers.findAndHookMethod(cls, "j", ev, new XC_MethodHook(){
                @Override protected void beforeHookedMethod(MethodHookParam param){
                    try{
                        String en=param.args[0].getClass().getName();
                        boolean dl=en.equals("com.x.video.tab.g8");
                        boolean off=en.equals("com.x.video.tab.v7");
                        if(!dl && !off) return;
                        Object s0=fieldVal(param.thisObject,"s0");
                        Object mp=fieldVal(s0,"a");
                        int idx=((Number)fieldVal(mp,"a")).intValue()+1;
                        Object j1=fieldVal(s0,"b");
                        Object s1=fieldVal(j1,"a");
                        long id=0;
                        try{ id=((Number)s1.getClass().getMethod("getId").invoke(s1)).longValue(); }catch(Throwable t){
                            Object w0=fieldVal(s1,"b"); Object h6=fieldVal(w0,"a"); id=((Number)fieldVal(h6,"a")).longValue();
                        }
                        if(id==0) return;
                        String url="https://x.com/i/status/"+id+"/video/"+idx;
                        Context ctx=currentContext(); if(ctx==null) return;
                        Intent intent=new Intent(); intent.setClassName("com.zen.douyinaudio","com.zen.douyinaudio.SaveService");
                        intent.putExtra("url",url); intent.putExtra("mode", off?"x_audio":"x_video");
                        if(android.os.Build.VERSION.SDK_INT>=26) ctx.startForegroundService(intent); else ctx.startService(intent);
                        param.setResult(null);
                    }catch(Throwable t){ XposedBridge.log(TAG+"immersive err "+t); }
                }
            });
        }catch(Throwable t){ XposedBridge.log(TAG+"immersive install err "+t); }
    }
    private static boolean isPromotedItem(Object item) {
        try {
            for (Field f : item.getClass().getDeclaredFields()) {
                if (f.getType().getName().equals("com.x.models.ff")) {
                    f.setAccessible(true);
                    if (f.get(item) != null) return true;
                }
                // nested promoted: field object containing ff field (event/trend)
                if (f.getType().getName().startsWith("com.x.models.") && !f.getType().isPrimitive()) {
                    f.setAccessible(true); Object v=f.get(item);
                    if (v!=null) for (Field g: v.getClass().getDeclaredFields()) if (g.getType().getName().equals("com.x.models.ff")) { g.setAccessible(true); if (g.get(v)!=null) return true; }
                }
            }
        } catch (Throwable ignored) {}
        return false;
    }
    private static java.util.List filterItems(java.util.List items) {
        java.util.List out=new java.util.ArrayList();
        for (Object item: items) {
            if (item==null) continue;
            if (isPromotedItem(item)) continue;
            // module container: field a List of module items with field a item
            try {
                Field a=item.getClass().getDeclaredField("a");
                if (java.util.List.class.isAssignableFrom(a.getType())) {
                    a.setAccessible(true); java.util.List inner=(java.util.List)a.get(item);
                    if (inner!=null && !inner.isEmpty()) {
                        boolean module=false; java.util.List kept=new java.util.ArrayList();
                        for (Object mi: inner) {
                            try { Field ia=mi.getClass().getDeclaredField("a"); ia.setAccessible(true); Object sub=ia.get(mi);
                                if (sub!=null && sub.getClass().getName().startsWith("com.x.models.timelines.items.")) { module=true; if(!isPromotedItem(sub)) kept.add(mi); continue; }
                            } catch(Throwable ignored){}
                            kept.add(mi);
                        }
                        if (module) { if (!kept.isEmpty()) out.add(item); continue; }
                    }
                }
            } catch(Throwable ignored){}
            out.add(item);
        }
        return out;
    }
    private static void hookDataAdBlock(XC_LoadPackage.LoadPackageParam lp) {
        try {
            Class<?> cls=Class.forName("com.x.repositories.urt.i", false, lp.classLoader);
            for (java.lang.reflect.Method m: cls.getDeclaredMethods()) {
                if (!java.lang.reflect.Modifier.isStatic(m.getModifiers())) continue;
                if (m.getParameterTypes().length==0 || m.getParameterTypes()[0]!=java.util.List.class) continue;
                if (!m.getReturnType().getName().equals("com.x.repositories.urt.o0")) continue;
                Object[] hp=new Object[m.getParameterTypes().length+1]; System.arraycopy(m.getParameterTypes(),0,hp,0,m.getParameterTypes().length); hp[hp.length-1]=new XC_MethodHook(){
                    @Override protected void afterHookedMethod(MethodHookParam param){
                        try{
                            Object r=param.getResult(); if(r==null) return;
                            Field a=r.getClass().getDeclaredField("a"); a.setAccessible(true);
                            Field b=r.getClass().getDeclaredField("b"); b.setAccessible(true);
                            java.util.List items=(java.util.List)a.get(r); if(items==null) return;
                            java.util.List filtered=filterItems(items);
                            if(filtered.size()!=items.size()){
                                Object nr=r.getClass().getDeclaredConstructor(java.util.List.class,java.util.List.class).newInstance(filtered,b.get(r));
                                param.setResult(nr);
                                XposedBridge.log(TAG+"adfilter removed "+(items.size()-filtered.size()));
                            }
                        }catch(Throwable t){ XposedBridge.log(TAG+"adfilter err "+t); }
                    }
                }; XposedHelpers.findAndHookMethod(cls, m.getName(), hp);
                XposedBridge.log(TAG+"adfilter hooked "+m);
            }
        } catch(Throwable t){ XposedBridge.log(TAG+"adfilter install err "+t); }
    }
    private static void hookAdBlock() {
        try {
            XposedBridge.hookAllMethods(TextView.class, "setText", new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam param) {
                    try {
                        if (param.args.length == 0 || !(param.args[0] instanceof CharSequence)) return;
                        String t = param.args[0].toString().trim();
                        if (!t.equals("广告") && !t.equals("Promoted") && !t.equals("推广") && !t.equals("Ad") && !(t.startsWith("由") && t.endsWith("推广"))) return;
                        final TextView tv = (TextView) param.thisObject;
                        tv.post(new Runnable() { @Override public void run() {
                            try {
                                android.view.ViewParent parent = tv.getParent();
                                View target = tv;
                                for (int i = 0; i < 8 && parent instanceof View; i++) {
                                    target = (View) parent;
                                    if (target.getHeight() > 300) break;
                                    parent = target.getParent();
                                }
                                target.setVisibility(View.GONE);
                                ViewGroup.LayoutParams lp = target.getLayoutParams();
                                if (lp != null) { lp.height = 0; target.setLayoutParams(lp); }
                            } catch (Throwable ignored) {}
                        }});
                    } catch (Throwable ignored) {}
                }
            });
        } catch (Throwable ignored) {}
        try {
            XposedBridge.hookAllMethods(android.app.Activity.class, "onResume", new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam param) {
                    final android.app.Activity act = (android.app.Activity) param.thisObject;
                    final android.os.Handler h = new android.os.Handler(android.os.Looper.getMainLooper());
                    final Runnable[] r = new Runnable[1];
                    r[0] = new Runnable() { @Override public void run() {
                        try { scanAds(act.getWindow().getDecorView(), 0); try { scanA11y(act.getWindow().getDecorView().createAccessibilityNodeInfo(), 0); } catch (Throwable ignored) {} android.app.NotificationManager nm = (android.app.NotificationManager) act.getSystemService(Context.NOTIFICATION_SERVICE); if (android.os.Build.VERSION.SDK_INT >= 26) nm.createNotificationChannel(new android.app.NotificationChannel("zenx", "ZenX", android.app.NotificationManager.IMPORTANCE_LOW)); android.app.Notification.Builder b = android.os.Build.VERSION.SDK_INT >= 26 ? new android.app.Notification.Builder(act, "zenx") : new android.app.Notification.Builder(act); nm.notify(9999, b.setSmallIcon(android.R.drawable.ic_dialog_info).setContentTitle("adscan").setContentText("texts=" + adTexts + " cds=" + adCds).build()); adTexts = 0; adCds = 0; } catch (Throwable ignored) {}
                        h.postDelayed(r[0], 1000);
                    }};
                    h.postDelayed(r[0], 500);
                }
            });
        } catch (Throwable ignored) {}
    }
    private static void scanAds(View v, int depth) {
        if (v == null || depth > 20) return;
        CharSequence cd = v.getContentDescription(); if (cd != null && cd.length() > 0) adCds++; if (cd != null && cd.toString().trim().equals("Ad")) { android.view.ViewParent parent = v.getParent(); View target = v; for (int i = 0; i < 8 && parent instanceof View; i++) { target = (View) parent; if (target.getHeight() > 300) break; parent = target.getParent(); } target.setVisibility(View.GONE); ViewGroup.LayoutParams lp = target.getLayoutParams(); if (lp != null) { lp.height = 0; target.setLayoutParams(lp); } } if (v instanceof TextView) {
            CharSequence cs = ((TextView) v).getText(); if (cs != null && cs.length() > 0) adTexts++;
            if (cs != null) { String t = cs.toString().trim();
                if (t.equals("Ad") || t.equals("广告") || t.equals("Promoted") || (t.startsWith("由") && t.endsWith("推广"))) {
                    android.view.ViewParent parent = v.getParent(); View target = v;
                    for (int i = 0; i < 8 && parent instanceof View; i++) { target = (View) parent; if (target.getHeight() > 300) break; parent = target.getParent(); }
                    target.setVisibility(View.GONE);
                    ViewGroup.LayoutParams lp = target.getLayoutParams();
                    if (lp != null) { lp.height = 0; target.setLayoutParams(lp); }
                }
            }
        }
        if (v instanceof ViewGroup) { ViewGroup g = (ViewGroup) v; for (int i = 0; i < g.getChildCount(); i++) scanAds(g.getChildAt(i), depth + 1); }
    }

    private static void scanA11y(AccessibilityNodeInfo n, int depth) {
        if (n == null || depth > 20) return;
        CharSequence t = n.getText();
        if (t != null && t.length() > 0) adTexts++;
        CharSequence cd = n.getContentDescription();
        if (cd != null && cd.length() > 0) adCds++;
        for (int i = 0; i < n.getChildCount(); i++) scanA11y(n.getChild(i), depth + 1);
    }
    private static void hookMenuButton() {
        try {
            XposedBridge.hookAllMethods(TextView.class, "setText", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    try {
                        if (param.args.length == 0 || !(param.args[0] instanceof CharSequence))
                            return;
                        if (!"复制视频链接".equals(param.args[0].toString().trim()))
                            return;
                        final TextView tv = (TextView) param.thisObject;
                        tv.post(new Runnable() {
                            @Override public void run() { addSaveButton(tv); }
                        });
                    } catch (Throwable ignored) {
                    }
                }
            });
        } catch (Throwable t) {
            XposedBridge.log(TAG + "button hook failed: " + t);
        }
    }

    // Add a 保存视频 pill in the blank right side of the copy-link row.
    private static void addSaveButton(TextView label) {
        try {
            if (!"复制视频链接".contentEquals(label.getText())) return;
            View row = findRow(label);
            if (row == null || !(row instanceof ViewGroup)) return;
            final ViewGroup group = (ViewGroup) row;
            for (int i = 0; i < group.getChildCount(); i++) {
                if ("zen-x-save".equals(group.getChildAt(i).getTag())) return;
            }
            Context ctx = label.getContext();
            float density = ctx.getResources().getDisplayMetrics().density;
            TextView button = new TextView(ctx);
            button.setTag("zen-x-save");
            button.setText("保存视频");
            button.setTextSize(14);
            button.setTextColor(0xFF000000);
            button.setGravity(android.view.Gravity.CENTER);
            int padH = Math.round(14 * density);
            int padV = Math.round(7 * density);
            button.setPadding(padH, padV, padH, padV);
            android.graphics.drawable.GradientDrawable bg =
                    new android.graphics.drawable.GradientDrawable();
            bg.setColor(0xFFFFFFFF);
            bg.setCornerRadius(999f);
            bg.setStroke(Math.max(1, Math.round(density)), 0xFFCFD9DE);
            button.setBackground(bg);
            button.setClickable(true);
            final View clickTarget = row;
            button.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    pendingUntil = System.currentTimeMillis() + 6000;
                    XposedBridge.log(TAG + "save button tapped");
                    if (!clickTarget.performClick()) {
                        View.OnClickListener l = getClickListener(clickTarget);
                        if (l != null) l.onClick(clickTarget);
                    }
                }
            });
            if (group instanceof android.widget.LinearLayout
                    && ((android.widget.LinearLayout) group).getOrientation()
                            == android.widget.LinearLayout.HORIZONTAL) {
                View spacer = new View(ctx);
                spacer.setTag("zen-x-save-spacer");
                group.addView(spacer, new android.widget.LinearLayout.LayoutParams(
                        0, 1, 1f));
                android.widget.LinearLayout.LayoutParams lp =
                        new android.widget.LinearLayout.LayoutParams(
                                ViewGroup.LayoutParams.WRAP_CONTENT,
                                ViewGroup.LayoutParams.WRAP_CONTENT);
                lp.gravity = android.view.Gravity.CENTER_VERTICAL;
                lp.rightMargin = Math.round(16 * density);
                group.addView(button, lp);
            } else if (group instanceof android.widget.FrameLayout) {
                android.widget.FrameLayout.LayoutParams lp =
                        new android.widget.FrameLayout.LayoutParams(
                                ViewGroup.LayoutParams.WRAP_CONTENT,
                                ViewGroup.LayoutParams.WRAP_CONTENT);
                lp.gravity = android.view.Gravity.END
                        | android.view.Gravity.CENTER_VERTICAL;
                lp.rightMargin = Math.round(16 * density);
                group.addView(button, lp);
            } else if (group instanceof android.widget.RelativeLayout) {
                android.widget.RelativeLayout.LayoutParams lp =
                        new android.widget.RelativeLayout.LayoutParams(
                                ViewGroup.LayoutParams.WRAP_CONTENT,
                                ViewGroup.LayoutParams.WRAP_CONTENT);
                lp.addRule(android.widget.RelativeLayout.ALIGN_PARENT_END);
                lp.addRule(android.widget.RelativeLayout.CENTER_VERTICAL);
                lp.rightMargin = Math.round(16 * density);
                group.addView(button, lp);
            } else {
                // Unknown container: overlay at the row's right edge.
                ViewGroup.LayoutParams lp = new ViewGroup.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT);
                group.addView(button, lp);
                button.post(new Runnable() {
                    @Override public void run() {
                        // Position is best-effort for exotic containers.
                    }
                });
            }
            XposedBridge.log(TAG + "save button added row="
                    + group.getClass().getSimpleName());
        } catch (Throwable t) {
            XposedBridge.log(TAG + "addSaveButton failed: " + t);
        }
    }

    private static View findRow(TextView label) {
        View v = label;
        View fallback = null;
        for (int depth = 0; v != null && depth < 6; depth++) {
            if (v instanceof ViewGroup && v != label) {
                if (fallback == null) fallback = v;
                if (getClickListener(v) != null || v.isClickable()) return v;
            }
            if (!(v.getParent() instanceof View)) break;
            v = (View) v.getParent();
        }
        return fallback;
    }

    private static View.OnClickListener getClickListener(View v) {
        try {
            Field f = View.class.getDeclaredField("mListenerInfo");
            f.setAccessible(true);
            Object info = f.get(v);
            if (info == null) return null;
            Field lf = info.getClass().getDeclaredField("mOnClickListener");
            lf.setAccessible(true);
            Object l = lf.get(info);
            return l instanceof View.OnClickListener ? (View.OnClickListener) l : null;
        } catch (Throwable t) {
            return null;
        }
    }


    // bug3: the sheet may not use TextView (Compose/Litho), so also
    // scan each dialog's accessibility tree for the copy-link row and
    // overlay the pill at its right side.
    private static void hookDialogOverlay() {
        try {
            XposedHelpers.findAndHookMethod(Dialog.class, "show", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    try {
                        Dialog d = (Dialog) param.thisObject;
                        if (!diag2Shown) {
                            diag2Shown = true;
                            diagToast(d.getContext(), "ZenX② 菜单窗口");
                        }
                        Window w = d.getWindow();
                        if (w == null) return;
                        final View decor = w.getDecorView();
                        final Dialog dialogRef = d;
                        decor.postDelayed(new Runnable() {
                            @Override public void run() {
                                try {
                                    AccessibilityNodeInfo n =
                                            decor.createAccessibilityNodeInfo();
                                    if (n != null && (findNode(n, 0,
                                            "订阅 Premium 以解锁可下载视频") != null
                                            || findNode(n, 0, "稍后再说") != null
                                            && findNode(n, 0, "升级") != null)) {
                                        dialogRef.dismiss();
                                        XposedBridge.log(TAG + "premium dialog blocked");
                                    }
                                } catch (Throwable ignored) {
                                }
                            }
                        }, 250);
                        long[] delays = new long[]{0, 200, 600, 1200};
                        for (long delay : delays) {
                            decor.postDelayed(new Runnable() {
                                @Override public void run() {
                                    tryOverlay(decor);
                                }
                            }, delay);
                        }
                    } catch (Throwable ignored) {
                    }
                }
            });
        } catch (Throwable t) {
            XposedBridge.log(TAG + "dialog overlay hook failed: " + t);
        }
    }


    private static void addFloating(View decor) {
        try {
            if (!(decor instanceof ViewGroup)) return;
            ViewGroup root = (ViewGroup) decor;
            for (int i = 0; i < root.getChildCount(); i++) {
                if ("zen-x-floating".equals(root.getChildAt(i).getTag()))
                    return;
            }
            Context ctx = decor.getContext();
            float density = ctx.getResources().getDisplayMetrics().density;
            TextView button = new TextView(ctx);
            button.setTag("zen-x-floating");
            button.setText("保存音频");
            button.setTextSize(14);
            button.setTextColor(0xFFFFFFFF);
            button.setGravity(android.view.Gravity.CENTER);
            button.setPadding(Math.round(16 * density),
                    Math.round(9 * density), Math.round(16 * density),
                    Math.round(9 * density));
            android.graphics.drawable.GradientDrawable bg =
                    new android.graphics.drawable.GradientDrawable();
            bg.setColor(0xFF1D9BF0);
            bg.setCornerRadius(999f);
            button.setBackground(bg);
            button.setClickable(true);
            button.setElevation(10 * density);
            button.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    audioPending = true;
                    Toast.makeText(v.getContext(),
                            "点菜单里的复制视频链接",
                            Toast.LENGTH_LONG).show();
                }
            });
            android.widget.FrameLayout.LayoutParams lp =
                    new android.widget.FrameLayout.LayoutParams(
                            android.widget.FrameLayout.LayoutParams.WRAP_CONTENT,
                            android.widget.FrameLayout.LayoutParams.WRAP_CONTENT);
            lp.gravity = android.view.Gravity.BOTTOM
                    | android.view.Gravity.END;
            lp.rightMargin = Math.round(16 * density);
            lp.bottomMargin = Math.round(96 * density);
            root.addView(button, lp);
            XposedBridge.log(TAG + "floating button added");
        } catch (Throwable t) {
            XposedBridge.log(TAG + "addFloating failed: " + t);
        }
    }

    private static void tryOverlay(View decor) {
        try {
            if (!(decor instanceof ViewGroup)) return;
            ViewGroup root = (ViewGroup) decor;
            for (int i = 0; i < root.getChildCount(); i++) {
                if ("zen-x-save-overlay".equals(root.getChildAt(i).getTag()))
                    return;
            }
            AccessibilityNodeInfo node = decor.createAccessibilityNodeInfo();
            if (node == null) return;
            android.graphics.Rect bounds = findNode(node, 0, "复制视频链接");
            if (bounds == null) bounds = findTextViewBounds(decor, "复制视频链接", 0);
            if (bounds == null) return;
            if (!diag3Shown) {
                diag3Shown = true;
                diagToast(decor.getContext(), "ZenX③ 找到复制行");
            }
            int[] loc = new int[2];
            decor.getLocationOnScreen(loc);
            int centerY = bounds.centerY() - loc[1];
            Context ctx = decor.getContext();
            float density = ctx.getResources().getDisplayMetrics().density;
            TextView button = new TextView(ctx);
            button.setTag("zen-x-save-overlay");
            button.setText("保存视频");
            button.setTextSize(14);
            button.setTextColor(0xFF000000);
            button.setGravity(android.view.Gravity.CENTER);
            int padH = Math.round(14 * density);
            int padV = Math.round(7 * density);
            button.setPadding(padH, padV, padH, padV);
            android.graphics.drawable.GradientDrawable bg =
                    new android.graphics.drawable.GradientDrawable();
            bg.setColor(0xFFFFFFFF);
            bg.setCornerRadius(999f);
            bg.setStroke(Math.max(1, Math.round(density)), 0xFFCFD9DE);
            button.setBackground(bg);
            button.setClickable(true);
            button.setElevation(8 * density);
            final int tapX = bounds.left - loc[0] + Math.round(40 * density);
            final int tapY = centerY;
            final View decorRef = decor;
            button.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    pendingUntil = System.currentTimeMillis() + 6000;
                    XposedBridge.log(TAG + "overlay save tapped");
                    dispatchTap(decorRef, tapX, tapY);
                }
            });
            button.measure(
                    View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
                    View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED));
            int bw = button.getMeasuredWidth();
            int bh = button.getMeasuredHeight();
            android.widget.FrameLayout.LayoutParams lp =
                    new android.widget.FrameLayout.LayoutParams(bw, bh);
            lp.leftMargin = Math.max(0, decor.getWidth() - bw
                    - Math.round(16 * density));
            lp.topMargin = Math.max(0, centerY - bh / 2);
            root.addView(button, lp);
            XposedBridge.log(TAG + "overlay button added y=" + centerY);
        } catch (Throwable t) {
            XposedBridge.log(TAG + "tryOverlay failed: " + t);
        }
    }

    private static android.graphics.Rect findNode(AccessibilityNodeInfo node,
                                                       int depth, String target) {
        if (node == null || depth > 14) return null;
        try {
            CharSequence text = node.getText();
            CharSequence desc = node.getContentDescription();
            if ((text != null && target.equals(text.toString().trim()))
                    || (desc != null && target.equals(desc.toString().trim()))) {
                android.graphics.Rect r = new android.graphics.Rect();
                node.getBoundsInScreen(r);
                if (r.width() > 0 && r.height() > 0) return r;
            }
            for (int i = 0; i < node.getChildCount(); i++) {
                android.graphics.Rect r = findNode(node.getChild(i), depth + 1, target);
                if (r != null) return r;
            }
        } catch (Throwable ignored) {
        }
        return null;
    }


    private static android.graphics.Rect findTextViewBounds(View v, String target,
                                                              int depth) {
        if (v == null || depth > 14) return null;
        if (v instanceof TextView) {
            CharSequence t = ((TextView) v).getText();
            if (t != null && target.equals(t.toString().trim())) {
                int[] loc = new int[2];
                v.getLocationOnScreen(loc);
                return new android.graphics.Rect(loc[0], loc[1],
                        loc[0] + v.getWidth(), loc[1] + v.getHeight());
            }
        }
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) {
                android.graphics.Rect r =
                        findTextViewBounds(g.getChildAt(i), target, depth + 1);
                if (r != null) return r;
            }
        }
        return null;
    }

    private static void dispatchTap(View decor, int x, int y) {
        try {
            long now = android.os.SystemClock.uptimeMillis();
            android.view.MotionEvent down = android.view.MotionEvent.obtain(
                    now, now, android.view.MotionEvent.ACTION_DOWN, x, y, 0);
            android.view.MotionEvent up = android.view.MotionEvent.obtain(
                    now, now + 60, android.view.MotionEvent.ACTION_UP, x, y, 0);
            decor.dispatchTouchEvent(down);
            decor.dispatchTouchEvent(up);
            down.recycle();
            up.recycle();
        } catch (Throwable t) {
            XposedBridge.log(TAG + "dispatchTap failed: " + t);
        }
    }


    // bug4 diagnostics: numbered toasts so Zen can report the stage.
    private static volatile boolean diag1Shown = false;
    private static volatile boolean diag2Shown = false;
    private static volatile boolean diag3Shown = false;

    private static void diagToast(Context ctx, String msg) {
        try {
            if (ctx != null) Toast.makeText(ctx, msg, Toast.LENGTH_SHORT).show();
        } catch (Throwable ignored) {
        }
    }

    private static void hookDiag() {
        try {
            XposedHelpers.findAndHookMethod(Application.class, "attach",
                    Context.class, new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            if (diag1Shown) return;
                            diag1Shown = true;
                            final Context ctx = (Context) param.args[0];
                            new android.os.Handler(android.os.Looper.getMainLooper())
                                    .postDelayed(new Runnable() {
                                        @Override public void run() {
                                            diagToast(ctx, "ZenX① 已加载");
                                        }
                                    }, 800);
                        }
                    });
        } catch (Throwable t) {
            XposedBridge.log(TAG + "diag hook failed: " + t);
        }
        // Also scan activity windows (sheet may live in the activity).
        try {
            XposedHelpers.findAndHookMethod(android.app.Activity.class, "onResume",
                    new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            try {
                                android.app.Activity a =
                                        (android.app.Activity) param.thisObject;
                                final View decor = a.getWindow().getDecorView();
                                decor.postDelayed(new Runnable() {
                                    @Override public void run() {
                                        /* copy twice for audio */
                                    }
                                }, 600);
                            } catch (Throwable ignored) {
                            }
                        }
                    });
        } catch (Throwable ignored) {
        }

        // bug5: sheet lives in the activity window; scan after touches.
        try {
            XposedHelpers.findAndHookMethod(android.app.Activity.class,
                    "dispatchTouchEvent", android.view.MotionEvent.class,
                    new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            try {
                                android.view.MotionEvent e =
                                        (android.view.MotionEvent) param.args[0];
                                if (syntheticTap) return;
                                if (e.getActionMasked()
                                        != android.view.MotionEvent.ACTION_UP)
                                    return;
                                long held = e.getEventTime() - e.getDownTime();
                                if (held > 350) {
                                    menuUntil = System.currentTimeMillis() + 15000;
                                    return;
                                }
                                if (System.currentTimeMillis() > menuUntil)
                                    return;
                                android.app.Activity a =
                                        (android.app.Activity) param.thisObject;
                                final View decor = a.getWindow().getDecorView();
                                int h = decor.getHeight();
                                int w = decor.getWidth();
                                float y = e.getRawY();
                                float x = e.getRawX();
                                if (y > h * 0.865f && y < h * 0.945f
                                        && x < w * 0.75f) {
                                    audioPending = true;
                                    menuUntil = 0;
                                    param.setResult(true);
                                    decor.postDelayed(new Runnable() {
                                        @Override public void run() {
                                            syntheticTap = true;
                                            dispatchTap(decor,
                                                    (int) (decor.getWidth() * 0.3f),
                                                    (int) (decor.getHeight() * 0.828f));
                                            syntheticTap = false;
                                        }
                                    }, 120);
                                }
                            } catch (Throwable ignored) {
                            }
                        }
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            try {
                                android.view.MotionEvent e =
                                        (android.view.MotionEvent) param.args[0];
                                if (e.getActionMasked()
                                        != android.view.MotionEvent.ACTION_UP)
                                    return;
                                android.app.Activity a =
                                        (android.app.Activity) param.thisObject;
                                final View decor = a.getWindow().getDecorView();
                                if (!diag2Shown) {
                                    diag2Shown = true;
                                    diagToast(a, "ZenX② 开始扫描");
                                }
                                long[] delays = new long[]{250, 700, 1400};
                                for (long delay : delays) {
                                    decor.postDelayed(new Runnable() {
                                        @Override public void run() {
                                            tryOverlay(decor);
                                        }
                                    }, delay);
                                }
                            } catch (Throwable ignored) {
                            }
                        }
                    });
        } catch (Throwable t) {
            XposedBridge.log(TAG + "touch scan hook failed: " + t);
        }
        // bug7: catch every new window root (sheet/popup/dialog).
        try {
            Class<?> wmg = Class.forName("android.view.WindowManagerGlobal");
            XposedBridge.hookAllMethods(wmg, "addView", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    try {
                        if (param.args.length == 0
                                || !(param.args[0] instanceof View)) return;
                        final View root = (View) param.args[0];
                        menuUntil = System.currentTimeMillis() + 20000;
                        root.postDelayed(new Runnable() {
                            @Override public void run() {
                                blockPremium(root);
                            }
                        }, 400);
                        if (!diag2Shown) {
                            diag2Shown = true;
                            diagToast(root.getContext(), "ZenX② 新窗口");
                        }
                        long[] delays = new long[]{150, 500, 1100};
                        for (long delay : delays) {
                            root.postDelayed(new Runnable() {
                                @Override public void run() {
                                    tryOverlay(root);
                                }
                            }, delay);
                        }
                    } catch (Throwable ignored) {
                    }
                }
            });
        } catch (Throwable t) {
            XposedBridge.log(TAG + "window hook failed: " + t);
        }
    }


    private static void blockPremium(View root) {
        try {
            AccessibilityNodeInfo n = root.createAccessibilityNodeInfo();
            boolean premium = n != null && (findNode(n, 0, "稍后再说") != null
                    || findNode(n, 0, "升级") != null);
            if (!premium) premium = findTextViewBounds(root, "稍后再说", 0) != null;
            if (premium) {
                root.dispatchKeyEvent(new android.view.KeyEvent(
                        android.view.KeyEvent.ACTION_DOWN,
                        android.view.KeyEvent.KEYCODE_BACK));
                root.dispatchKeyEvent(new android.view.KeyEvent(
                        android.view.KeyEvent.ACTION_UP,
                        android.view.KeyEvent.KEYCODE_BACK));
                XposedBridge.log(TAG + "premium sheet blocked");
            }
        } catch (Throwable ignored) {
        }
    }

    private static void hookRootTouch() {
        try {
            XposedHelpers.findAndHookMethod(View.class, "dispatchTouchEvent",
                    android.view.MotionEvent.class, new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            try {
                                if (syntheticTap) return;
                                View v = (View) param.thisObject;
                                if (v.getParent() != null) return;
                                android.view.MotionEvent e =
                                        (android.view.MotionEvent) param.args[0];
                                if (e.getActionMasked()
                                        != android.view.MotionEvent.ACTION_UP)
                                    return;
                                long held = e.getEventTime() - e.getDownTime();
                                if (held > 250) {
                                    menuUntil = System.currentTimeMillis() + 20000;
                                    return;
                                }
                                if (System.currentTimeMillis() > menuUntil)
                                    return;
                                int h = v.getHeight();
                                int w = v.getWidth();
                                float y = e.getRawY();
                                float x = e.getRawX();
                                if (y > h * 0.86f && y < h * 0.95f
                                        && x < w * 0.8f) {
                                    audioPending = true;
                                    menuUntil = 0;
                                    param.setResult(true);
                                    final View root = v;
                                    root.postDelayed(new Runnable() {
                                        @Override public void run() {
                                            syntheticTap = true;
                                            dispatchTap(root,
                                                    (int) (root.getWidth() * 0.3f),
                                                    (int) (root.getHeight() * 0.828f));
                                            syntheticTap = false;
                                        }
                                    }, 120);
                                }
                            } catch (Throwable ignored) {
                            }
                        }
                    });
        } catch (Throwable t) {
            XposedBridge.log(TAG + "root touch hook failed: " + t);
        }
    }

    private static void hookClipboard(XC_LoadPackage.LoadPackageParam lpparam) {
        try {
            XposedHelpers.findAndHookMethod(android.content.ClipboardManager.class,
                    "setPrimaryClip", ClipData.class, new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            ClipData clip = (ClipData) param.args[0];
                            if (clip != null && clip.getItemCount() > 0) {
                                CharSequence text = clip.getItemAt(0).getText();
                                if (text != null) handleCopied(text.toString());
                            }
                        }
                    });
        } catch (Throwable t) {
            XposedBridge.log(TAG + "clipboard hook failed: " + t);
        }
        try {
            XposedHelpers.findAndHookMethod(android.text.ClipboardManager.class,
                    "setText", CharSequence.class, new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            if (param.args[0] != null)
                                handleCopied(param.args[0].toString());
                        }
                    });
        } catch (Throwable ignored) {
        }
        try {
            Class<?> proxy = Class.forName("android.content.IClipboard$Stub$Proxy",
                    false, lpparam.classLoader);
            XposedBridge.hookAllMethods(proxy, "setPrimaryClip", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    for (Object a : param.args) {
                        if (a instanceof ClipData) {
                            ClipData clip = (ClipData) a;
                            if (clip.getItemCount() > 0) {
                                CharSequence text = clip.getItemAt(0).getText();
                                if (text != null) handleCopied(text.toString());
                            }
                            break;
                        }
                    }
                }
            });
        } catch (Throwable ignored) {
        }
    }

    private static void handleCopied(String text) {
        try {
            Matcher m = STATUS_URL.matcher(text);
            String url;
            if (m.find()) {
                url = m.group(0);
            } else {
                Matcher d = java.util.regex.Pattern.compile(
                        "(?:video\\.twimg\\.com|pbs\\.twimg\\.com)/[^\\s]+\\.mp4[^\\s]*")
                        .matcher(text);
                if (!d.find()) return;
                url = d.group(0);
            }
            long now = System.currentTimeMillis();
            if (url.equals(lastUrl) && now - lastTrigger < 2000) return;
            if (url.equals(lastUrl) && now - lastTrigger < 120000)
                audioPending = true;
            lastUrl = url;
            lastTrigger = now;
            pendingUntil = 0;
            Context ctx = currentContext();
            if (ctx == null) {
                XposedBridge.log(TAG + "no context for save");
                return;
            }
            Intent intent = new Intent();
            intent.setClassName("com.zen.douyinaudio",
                    "com.zen.douyinaudio.SaveService");
            intent.putExtra("url", "https://" + url);
            intent.putExtra("mode", audioPending ? "x_audio" : "x_video");
            audioPending = false;
            try {
                if (android.os.Build.VERSION.SDK_INT >= 26)
                    ctx.startForegroundService(intent);
                else
                    ctx.startService(intent);
            } catch (Throwable t) {
                XposedBridge.log(TAG + "start service failed, in-process fallback: " + t);
                final Context app = ctx.getApplicationContext();
                final String saveUrl = "https://" + url;
                new Thread(new Runnable() {
                    @Override public void run() {
                        try {
                            XSave.run(app, saveUrl);
                        } catch (Throwable e) {
                            Saver.toast(app, "视频保存失败：" + Saver.shortReason(e));
                        }
                    }
                }, "ZenXSave").start();
            }
            XposedBridge.log(TAG + "save triggered " + url);
        } catch (Throwable t) {
            XposedBridge.log(TAG + "handleCopied failed: " + t);
        }
    }

    private static Context currentContext() {
        try {
            Object app = XposedHelpers.callStaticMethod(
                    Class.forName("android.app.ActivityThread"),
                    "currentApplication");
            return app instanceof Application ? (Application) app : null;
        } catch (Throwable t) {
            return null;
        }
    }

    private static void hookToast() {
        try {
            XposedHelpers.findAndHookMethod(Toast.class, "show", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    try {
                        if (System.currentTimeMillis() - lastTrigger > 4000) return;
                        Toast toast = (Toast) param.thisObject;
                        View view = toast.getView();
                        String texts = collectTexts(view);
                        if (texts.contains("复制") || texts.contains("链接")
                                || texts.toLowerCase().contains("copied")) {
                            param.setResult(null);
                        }
                    } catch (Throwable ignored) {
                    }
                }
            });
        } catch (Throwable ignored) {
        }
    }

    private static String collectTexts(View v) {
        StringBuilder sb = new StringBuilder();
        collect(v, sb, 0);
        return sb.toString();
    }

    private static void collect(View v, StringBuilder sb, int depth) {
        if (v == null || depth > 6) return;
        CharSequence cd = v.getContentDescription(); if (cd != null && cd.length() > 0) adCds++; if (cd != null && cd.toString().trim().equals("Ad")) { android.view.ViewParent parent = v.getParent(); View target = v; for (int i = 0; i < 8 && parent instanceof View; i++) { target = (View) parent; if (target.getHeight() > 300) break; parent = target.getParent(); } target.setVisibility(View.GONE); ViewGroup.LayoutParams lp = target.getLayoutParams(); if (lp != null) { lp.height = 0; target.setLayoutParams(lp); } } if (v instanceof TextView) {
            CharSequence t = ((TextView) v).getText();
            if (t != null) sb.append(t).append(' ');
        }
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++)
                collect(g.getChildAt(i), sb, depth + 1);
        }
    }
}
