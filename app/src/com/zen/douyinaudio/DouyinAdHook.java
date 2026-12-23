package com.zen.douyinaudio;

import android.app.Application;
import android.content.Context;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import de.robv.android.xposed.AndroidAppHelper;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

// 1.7bug1 (2026-12-20): Douyin feed ad + live-recommendation
// filtering, requested by Zen after a Buick ad appeared in the
// recommend feed; live cards must not appear in 推荐 either
// (live is entered via the top 直播 tab only).
//
// Markers verified offline against the exact Douyin 41.3.0
// package (versionCode 410300, com.ss.android.ugc.aweme):
//   Aweme (classes18.dex): boolean field isAd,
//     AwemeRawAd field awemeRawAd, int awemeType,
//     IRoom liveRoom, long liveId, method isLive(),
//     getAwemeRawAd().
//   FeedItemList (classes39.dex): List items / preloadAds /
//     preloadAwemes, getItems()/getItemsNotNull()/getItemsP(),
//     setItems()/setItemsP(), getPreloadAds()/setPreloadAds(),
//     getPreloadAwemes().
// Ad = isAd true OR awemeRawAd non-null (raw_ad_data only
// rides on ad awemes). Live = isLive() only: a normal video
// whose author happens to be live can carry liveRoom for the
// avatar ring, so liveRoom/liveId alone must NOT drop it;
// those are counted in diag to prove the distinction.
// The live tab itself uses the webcast room feed, not the
// aweme FeedItemList, so filtering live awemes here should
// not break entering live via the top tab -- Zen to verify.
//
// Data layer only, separate class; Douyin save logic in
// MainHook/Saver untouched. Every hook is fail-open: any
// error leaves the original list alone.
public final class DouyinAdHook {
    private static final String TAG = "DyAd: ";
    private static final String VER = "1.7fix1";

    private static Field fIsAd;
    private static Field fRawAd;
    private static Field fAwemeType;
    private static Field fLiveRoom;
    private static Method mIsLive;
    private static volatile boolean reflectReady = false;

    private static final AtomicInteger seen = new AtomicInteger();
    private static final AtomicInteger droppedAd = new AtomicInteger();
    private static final AtomicInteger droppedLive = new AtomicInteger();
    private static final AtomicInteger rawAdOnly = new AtomicInteger();
    private static final AtomicInteger liveRoomOnly = new AtomicInteger();
    private static volatile boolean firstDiagDone = false;
    private static volatile boolean installDiagDone = false;

    private DouyinAdHook() {
    }

    static void init(XC_LoadPackage.LoadPackageParam lp) {
        try {
            Class<?> aweme = Class.forName("com.ss.android.ugc.aweme.feed.model.Aweme", false, lp.classLoader);
            fIsAd = aweme.getDeclaredField("isAd");
            fIsAd.setAccessible(true);
            fRawAd = aweme.getDeclaredField("awemeRawAd");
            fRawAd.setAccessible(true);
            fAwemeType = aweme.getDeclaredField("awemeType");
            fAwemeType.setAccessible(true);
            fLiveRoom = aweme.getDeclaredField("liveRoom");
            fLiveRoom.setAccessible(true);
            mIsLive = aweme.getMethod("isLive");
            reflectReady = true;
        } catch (Throwable t) {
            XposedBridge.log(TAG + "reflect failed, ad filter off: " + t);
            return;
        }

        final Class<?> feedList;
        try {
            feedList = Class.forName("com.ss.android.ugc.aweme.feed.model.FeedItemList", false, lp.classLoader);
        } catch (Throwable t) {
            XposedBridge.log(TAG + "FeedItemList not found: " + t);
            return;
        }

        // Constructor: filter fields in place so direct field
        // access (items/preloadAwemes) is clean too, and clear
        // preloadAds so client-side ad insertion has nothing
        // to insert.
        try {
            XposedBridge.hookAllConstructors(feedList, new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    try {
                        filterField(param.thisObject, "items");
                        filterField(param.thisObject, "preloadAwemes");
                        clearField(param.thisObject, "preloadAds");
                    } catch (Throwable ignored) {
                    }
                }
            });
        } catch (Throwable t) {
            XposedBridge.log(TAG + "ctor hook failed: " + t);
        }

        // Setters: cached/restored lists re-enter through here.
        String[] setters = {"setItems", "setItemsP"};
        for (final String s : setters) {
            try {
                XposedBridge.hookAllMethods(feedList, s, new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) {
                        try {
                            if (param.args.length > 0
                                    && param.args[0] instanceof List) {
                                List<?> filtered =
                                        filterList((List<?>) param.args[0]);
                                if (filtered != null) param.args[0] = filtered;
                            }
                        } catch (Throwable ignored) {
                        }
                    }
                });
            } catch (Throwable t) {
                XposedBridge.log(TAG + s + " hook failed: " + t);
            }
        }
        try {
            XposedBridge.hookAllMethods(feedList, "setPreloadAds",
                    new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            try {
                                if (param.args.length > 0)
                                    param.args[0] = new ArrayList<Object>();
                            } catch (Throwable ignored) {
                            }
                        }
                    });
        } catch (Throwable t) {
            XposedBridge.log(TAG + "setPreloadAds hook failed: " + t);
        }

        // Getters: last line for lists built before hooks or
        // mutated behind our back. Return a filtered copy;
        // never mutate the host's list here.
        String[] getters = {"getItems", "getItemsNotNull", "getItemsP",
                "getPreloadAwemes"};
        for (final String g : getters) {
            try {
                XposedBridge.hookAllMethods(feedList, g, new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        try {
                            Object r = param.getResult();
                            if (r instanceof List) {
                                List<?> filtered = filterList((List<?>) r);
                                if (filtered != null) param.setResult(filtered);
                            }
                        } catch (Throwable ignored) {
                        }
                    }
                });
            } catch (Throwable t) {
                XposedBridge.log(TAG + g + " hook failed: " + t);
            }
        }
        try {
            XposedBridge.hookAllMethods(feedList, "getPreloadAds",
                    new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            try {
                                Object r = param.getResult();
                                if (r instanceof List && !((List<?>) r).isEmpty())
                                    param.setResult(new ArrayList<Object>());
                            } catch (Throwable ignored) {
                            }
                        }
                    });
        } catch (Throwable t) {
            XposedBridge.log(TAG + "getPreloadAds hook failed: " + t);
        }

        XposedBridge.log(TAG + "installed ver=" + VER);
        diag("ad/live filter installed ver=" + VER);
    }

    // 1.7fix1 (2026-12-23): Zen's feed went slow / would not
    // refresh with scope on, normal with scope off, and diag
    // showed zero ad/live drop lines. Cause: getter hooks ran
    // filterList on every getItems() call, reflection-scanning
    // the whole list each time even when nothing dropped.
    // Cache the verdict by list identity + size so repeat
    // getter calls on the same list are O(1).
    private static final java.util.Map<List<?>, Object[]> filterCache =
            java.util.Collections.synchronizedMap(
                    new java.util.WeakHashMap<List<?>, Object[]>());
    private static final Object NO_DROP = new Object();

    // Returns a filtered copy, or null when nothing drops
    // (caller keeps the original list untouched).
    private static List<?> filterList(List<?> list) {
        if (!reflectReady || list == null || list.isEmpty()) return null;
        int size = list.size();
        Object[] hit = filterCache.get(list);
        if (hit != null && ((Integer) hit[0]).intValue() == size) {
            return hit[1] == NO_DROP ? null : (List<?>) hit[1];
        }
        ArrayList<Object> out = null;
        for (int i = 0; i < list.size(); i++) {
            Object item = list.get(i);
            int verdict = verdict(item);
            if (verdict == 0) {
                if (out != null) out.add(item);
            } else {
                if (out == null) {
                    out = new ArrayList<Object>(list.size());
                    for (int j = 0; j < i; j++) out.add(list.get(j));
                }
                if (verdict == 1) droppedAd.incrementAndGet();
                else droppedLive.incrementAndGet();
            }
        }
        if (out != null) diagCounts();
        filterCache.put(list, new Object[]{Integer.valueOf(size),
                out == null ? NO_DROP : out});
        return out;
    }

    // 0 keep, 1 ad, 2 live. Non-Aweme items always keep.
    private static int verdict(Object item) {
        if (item == null) return 0;
        try {
            if (!fIsAd.getDeclaringClass().isInstance(item)) return 0;
            seen.incrementAndGet();
            boolean isAd = fIsAd.getBoolean(item);
            boolean rawAd = fRawAd.get(item) != null;
            if (isAd) return 1;
            if (rawAd) {
                rawAdOnly.incrementAndGet();
                return 1;
            }
            Object live = mIsLive.invoke(item);
            if (Boolean.TRUE.equals(live)) return 2;
            if (fLiveRoom.get(item) != null)
                liveRoomOnly.incrementAndGet();
            return 0;
        } catch (Throwable t) {
            return 0;
        }
    }

    private static void filterField(Object obj, String name) {
        try {
            Field f = obj.getClass().getDeclaredField(name);
            f.setAccessible(true);
            Object v = f.get(obj);
            if (v instanceof List) {
                List<?> filtered = filterList((List<?>) v);
                if (filtered != null) f.set(obj, filtered);
            }
        } catch (Throwable ignored) {
        }
    }

    private static void clearField(Object obj, String name) {
        try {
            Field f = obj.getClass().getDeclaredField(name);
            f.setAccessible(true);
            Object v = f.get(obj);
            if (v instanceof List && !((List<?>) v).isEmpty())
                f.set(obj, new ArrayList<Object>());
        } catch (Throwable ignored) {
        }
    }

    private static void diagCounts() {
        // First drop proves the filter runs; then sparse
        // heartbeats so diag stays readable.
        int total = droppedAd.get() + droppedLive.get();
        if (!firstDiagDone || total <= 3) {
            firstDiagDone = true;
            diag("ad/live first drop ver=" + VER
                    + " seen=" + seen.get()
                    + " ad=" + droppedAd.get()
                    + " live=" + droppedLive.get()
                    + " rawAdOnly=" + rawAdOnly.get()
                    + " liveRoomOnlyKept=" + liveRoomOnly.get());
        } else if (total % 20 == 0) {
            diag("ad/live counts ver=" + VER
                    + " seen=" + seen.get()
                    + " ad=" + droppedAd.get()
                    + " live=" + droppedLive.get()
                    + " rawAdOnly=" + rawAdOnly.get()
                    + " liveRoomOnlyKept=" + liveRoomOnly.get());
        }
    }

    private static void diag(String line) {
        try {
            Application app = AndroidAppHelper.currentApplication();
            if (app == null) {
                if (!installDiagDone) {
                    // No context yet at install; first-drop diag
                    // will carry the version marker instead.
                    XposedBridge.log(TAG + line);
                }
                return;
            }
            installDiagDone = true;
            DouyinDiag.send((Context) app, line);
        } catch (Throwable ignored) {
        }
    }
}
