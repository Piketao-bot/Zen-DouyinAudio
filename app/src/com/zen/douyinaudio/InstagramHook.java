package com.zen.douyinaudio;

import android.app.Activity;
import android.app.Application;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.view.ContextThemeWrapper;
import android.content.pm.ApplicationInfo;
import android.graphics.Color;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.media.MediaMuxer;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.provider.MediaStore;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.StringReader;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.ByteBuffer;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;

import de.robv.android.xposed.AndroidAppHelper;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

import org.xmlpull.v1.XmlPullParser;
import org.xmlpull.v1.XmlPullParserFactory;

// Instagram support (1.4-test16), clean-room own code. Isolated branch:
// MainHook dispatches here only for com.instagram.android. Douyin/XHS/
// Threads code paths untouched.
//
// Auto-adapt (Zen requirement, same as Threads): no obfuscated names are
// pinned. The Media model class name is unobfuscated in Meta apps
// (com.instagram.feed.media.Media, as in Threads); its accessors are
// discovered at runtime by dex marker scan (ThreadsDexScan: methods on
// Media referencing "video_versions" / "carousel_media" /
// "video_dash_manifest" / "logging_info_token"). If discovery is
// ambiguous or missing, nothing is installed for that layer (fail-open).
//
// Save entry (1.6bug14, Zen decision): copy-link, like Threads.
// Copy once = save video, copy the same post again within 2min =
// save audio, duplicate fires within 2s ignored. The official
// ... menu is untouched (no overlay buttons, no sheet binding).
// Copy funnel verified in IG 459.0.0.47.68: X.0R8h static
// share-link dispatch (A02 media Function0 / A03+A04 ReelItem),
// gated on share-target enum COPY_LINK; the Media dict is
// resolved deterministically from the supplier capture /
// ReelItem field graph (shallowest unique dict, refuse on
// ambiguity), never from latest capture, so no cross-post mixup.
// Capture layers below remain diag-only.
//
// Ad-blocking (test10+): view-label hiding. test8/9 boundary hooks
// never saw the cached delivery path and taxed scrolling, so they are
// removed. A cheap TextView.setText check for sponsored labels
// collapses the enclosing post container; recycling restores it.
// test16: cross-promo (Facebook 为你精选/获取应用) labels are Litho
// drawables and component classes are obfuscated X.*, so view
// matching failed. Instead boundary-filter feed items whose unit
// name contains NETEGO (earlier samples: MEDIA / CLIPS_NETEGO /
// EXPLORE_STORY), with only a cached unit-accessor check per item.
public class InstagramHook {
    private static final String TAG = "ZenIG: ";
    private static final String IG_PKG = "com.instagram.android";
    private static final String MEDIA_CLASS = "com.instagram.feed.media.Media";
    private static final String REL_DIR = "Movies/Instagram";
    private static final String REL_DIR_AUDIO = "Music/Instagram";
    private static final long CAPTURE_MAX_AGE_MS = 180000;
    // 1.6bug14 copy-link save state: key -> {atMs, audioFlag}.
    private static final long SECOND_COPY_WINDOW_MS = 120000;
    private static final java.util.concurrent.ConcurrentHashMap<String, long[]>
            lastCopy =
            new java.util.concurrent.ConcurrentHashMap<String, long[]>();
    private static volatile boolean copyHookInstalled;
    private static volatile boolean captureInstalled;

    private static volatile ClassLoader loader;
    private static volatile Context appCtx;
    private static volatile Activity lastActivity;
    private static volatile Class<?> mediaClass;
    private static volatile Method videoVersionsMethod;
    private static volatile Method carouselMethod;
    private static volatile Method dashMethod;
    private static volatile Method mediaIdMethod;
    private static volatile boolean scanDone;
    private static final AtomicBoolean SAVING = new AtomicBoolean(false);
    // 1.4.8: sequential save queue + progress pill (Zen request).
    private static final java.util.ArrayDeque<SaveJob> SAVE_QUEUE =
            new java.util.ArrayDeque<SaveJob>();
    private static final int SAVE_QUEUE_MAX = 5;
    private static TextView progressView;
    private static volatile int progressGen;
    private static final class SaveJob {
        SourceBundle bundle; boolean video; String id;
        SaveJob(SourceBundle b, boolean v, String i) {
            bundle = b; video = v; id = i;
        }
    }
    private static volatile long lastExcLogAt;
    // Capture layers are diag-only since 1.6bug14 (copy-link
    // binding is deterministic; no sheet freeze).
    // 1.6bug32: audit found no consumer at all (history /
    // lastMedia / net urls are written, never read by the
    // copy-link save path), while the hooks tax every
    // accessor/tree read and URL construction. Default OFF;
    // code kept so a future diag build can flip one flag.
    private static final boolean CAPTURE_LAYERS_ENABLED = false;
    private static volatile Object lastMedia;
    private static volatile List<String> lastUrls;
    private static volatile Object lastUrlsMedia;
    private static volatile String lastDashManifest;
    private static volatile Object lastDashMedia;
    private static volatile long lastDashAt;
    private static volatile long lastCaptureAt;
    private static volatile int captureCount;
    private static final class CaptureEntry {
        Object media;
        List<String> urls;
        String dash;
        String id;
        long at;
        String layer;
        boolean complete() {
            return media != null && id != null && !"?".equals(id)
                    && ((urls != null && !urls.isEmpty()) || dash != null);
        }
    }
    private static final List<CaptureEntry> captureHistory =
            new ArrayList<CaptureEntry>();
    private static volatile Object lastBroadMedia;
    private static volatile Object lastCtorMedia;
    private static volatile long lastCtorAt;
    private static volatile String lastNetUrl;
    private static volatile long lastNetAt;
    // 1.6bug10: recent net-captured mp4 urls, to cross-check
    // which post-sheet candidate is actually playing.
    private static final List<Object[]> netUrlHistory =
            new ArrayList<Object[]>(); // {url, at}
    private static volatile int vvCalls, carouselCalls, dashCalls, idCalls;
    private static volatile int anyAccessorCalls, ctorCalls, saveRepoCalls, netCalls;
    private static final java.util.concurrent.ConcurrentHashMap<String, Integer>
            accessorCallCounts = new java.util.concurrent.ConcurrentHashMap<String, Integer>();
    // test10 view-label ad-block state
    private static volatile int adViewHidden, adViewRestored;
    private static volatile boolean adToastShown;
    // test13: WeakHashMap instead of setTag(int,...) — generateViewId()
    // is not an application-specific resource id and throws.

    // 1.7fix18: long-caption ad tail (Zen 12-24 06:19
    // Vantix ad: actions + multi-line caption stayed,
    // header/media collapsed). Caption row height >400
    // hit the "second tall row = next post media" break
    // in both initial expand and tail-extend. A long
    // caption row carries >=40 chars of sentence text
    // and no header markers (avatar cd / more-actions
    // cd); a normal media row's overlay text is short.
    // Only ever consulted inside a proven ad group
    // after its actions row, so normal captions (no
    // proven group) are never eaten.
    private static boolean isLongCaptionRow(View row) {
        try {
            int h = row.getHeight();
            if (h <= 400 || h > 1400) return false;
            int textLen = 0;
            java.util.ArrayDeque<View> stack =
                    new java.util.ArrayDeque<View>();
            stack.push(row);
            int budget = 200;
            while (!stack.isEmpty() && budget-- > 0) {
                View v = stack.pop();
                CharSequence cd = v.getContentDescription();
                if (cd != null) {
                    String t = cd.toString();
                    if (t.contains("\u7684\u5934\u50cf")
                            || t.contains("\u66f4\u591a\u64cd\u4f5c"))
                        return false;
                }
                String t = null;
                if (v instanceof TextView) {
                    CharSequence cs = ((TextView) v).getText();
                    if (cs != null) t = cs.toString().trim();
                }
                if (t == null || t.isEmpty()) t = reflectedText(v);
                if (t != null) textLen += t.trim().length();
                if (v instanceof ViewGroup) {
                    ViewGroup g = (ViewGroup) v;
                    for (int i = g.getChildCount() - 1; i >= 0; i--)
                        stack.push(g.getChildAt(i));
                }
            }
            return textLen >= 40;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static final java.util.WeakHashMap<View, CollapsedState> collapsedContainers =
            new java.util.WeakHashMap<View, CollapsedState>();
    private static final java.util.WeakHashMap<View, View> adLabelContainers =
            new java.util.WeakHashMap<View, View>();
    // test19: sponsored feed posts are separate RecyclerView rows
    // (header/media/actions...). Header container -> all collapsed
    // sibling rows of the same post, restored together.
    private static final java.util.WeakHashMap<View, java.util.List<View>>
            collapsedGroups =
            new java.util.WeakHashMap<View, java.util.List<View>>();
    // 1.7fix25: proven-ad state recorded at collapse
    // time. Diag 12-24 06:41:52 header/media/CTA each
    // collapsed as single-row groups, then tail-probe
    // proven=false: Litho clears label texts in
    // collapsed rows, so re-scanning subtreeHasAdKind
    // in extendCollapsedTail loses proof and the
    // orphan gate never even probes.
    private static final java.util.WeakHashMap<java.util.List<View>, Boolean>
            provenGroups =
            new java.util.WeakHashMap<java.util.List<View>, Boolean>();
    private static final java.util.WeakHashMap<java.util.List<View>, Boolean>
            orphanProbeLogged =
            new java.util.WeakHashMap<java.util.List<View>, Boolean>();
    // 1.6bug41: rows with a layout guard installed (below).
    private static final java.util.WeakHashMap<View, Boolean>
            recycleProbeLogged =
            new java.util.WeakHashMap<View, Boolean>();
    private static final java.util.WeakHashMap<View, Boolean>
            collapseGuardInstalled =
            new java.util.WeakHashMap<View, Boolean>();
    // test33: no alpha two-phase (flash remained); collapse
    // immediately in the same sweep that finds the label.
    private static volatile long lastAdSkipLogAt;
    private static volatile boolean viewLabelHookInstalled;
    private static volatile boolean bindHookInstalled;
    // 1.4.3: runtime adapter discovery (base-class bind hook never
    // logged/fired on IG's shaded RecyclerView; early diag also lost
    // before app context exists). Hook the real adapter hierarchy.
    private static final java.util.Set<String> bindHookedClasses =
            java.util.Collections.synchronizedSet(new java.util.HashSet<String>());
    private static volatile int bindHidden;
    // adapter -> sponsored header positions, so following body
    // rows bound later can be collapsed before draw too.
    private static final java.util.WeakHashMap<Object, java.util.Set<Integer>>
            sponsoredPositions =
            new java.util.WeakHashMap<Object, java.util.Set<Integer>>();
    private static volatile boolean coldSweepStarted;
    // test17 boundary state (NETEGO promo + AdPreviewConfig sponsored)
    private static volatile Class<?> feedItemClass;
    private static volatile Method unitAccessorMethod;
    private static volatile int netegoBoundaryInstalled;
    private static volatile int netegoRemoved;
    private static volatile long lastNetegoLogAt;
    private static volatile int boundaryCalls;
    private static volatile int previewNonNullTotal;
    private static volatile int mediaSeenTotal;
    private static final java.util.concurrent.ConcurrentHashMap<String, Integer>
            unitCounts = new java.util.concurrent.ConcurrentHashMap<String, Integer>();
    private static final java.util.concurrent.ConcurrentHashMap<String, Integer>
            hookCallCounts = new java.util.concurrent.ConcurrentHashMap<String, Integer>();
    private static volatile java.util.List<java.lang.reflect.Field> mediaExtractorFields;
    private static volatile java.util.List<Method> mediaExtractorMethods;
    private static volatile Method adPreviewMethod;
    private static volatile java.lang.reflect.Field adPreviewField;

    private static final class CollapsedState {
        int height;
        int measuredHeight; // 1.7fix17: lp.height is WRAP_CONTENT(-2) for RV rows
        int visibility;
        boolean hasParams;
        float alpha = 1f;
        int marginTop, marginBottom, marginLeft, marginRight;
        int padTop, padBottom, padLeft, padRight;
        int minHeight;
    }

    public static void init(XC_LoadPackage.LoadPackageParam lpparam) {
        loader = lpparam.classLoader;
        log("init instagram 1.7fix45 copy-link save + adblock sweep"
                + " clips/midcard block + ad-field probe");
        installCrashDiag();
        // test18 cold start: sponsored labels can be bound from cache
        // before dex discovery finishes, so install the setText hook
        // and start the sweep before anything else.
        // test36: setText hide + sweep only (200ms, visible+edge
        // RecyclerView children, 300-node budget/child,
        // immediate collapse; promo labels included).
        // Boundary NETEGO hooks and bind prehide stay disabled
        // (lag/flash); sweep never restores collapsed rows.
        installViewLabelAdBlock();
        installBindAdBlock(); // 1.7fix25 restore-only
        installPandoAdFilter();
        installClipsAdBlockSeed();
        installMidcardBlock();
        installUserTouchGuard();
        startColdStartSweep();
        // 1.6bug11: start discovery at init, not Application
        // onCreate; fast path needs no Context.
        startDiscovery();
        try {
            XposedHelpers.findAndHookMethod(Application.class, "onCreate",
                    new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            appCtx = (Context) param.thisObject;
                            String crashHandler = "?";
                            try {
                                Thread.UncaughtExceptionHandler h =
                                        Thread.getDefaultUncaughtExceptionHandler();
                                crashHandler = h == null ? "null"
                                        : h.getClass().getName();
                            } catch (Throwable ignored) {
                            }
                            diag("diag file init: hook loaded ver=1.7fix45, Download/ZenInstagramDiag.txt"
                                    + " crashHandler=" + crashHandler);
                            startDiscovery();
                        }
                    });
        } catch (Throwable t) {
            log("app hook failed: " + t);
        }
        try {
            XposedHelpers.findAndHookMethod(Activity.class, "onResume",
                    new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            lastActivity = (Activity) param.thisObject;
                            if (appCtx == null) {
                                appCtx = lastActivity.getApplicationContext();
                                startDiscovery();
                            }
                        }
                    });
        } catch (Throwable t) {
            log("activity hook failed: " + t);
        }
    }

    // 1.6bug29 data-layer ad filter: view-level swipe fought
    // Zen's own scrolling (diag 21:44 stage 0-13, ad kept
    // bouncing back). Filter ad Media trees (is_ad /
    // is_sponsored / sponsor_tags, verified in IG 459 dex)
    // out of Pando list results before they reach the feed /
    // Reels list; view swipe stays as fallback only.
    private static volatile boolean pandoFilterInstalled;
    private static final java.util.concurrent.atomic.AtomicInteger
            pandoRemoved = new java.util.concurrent.atomic.AtomicInteger();

    // 1.6bug31 audit: bug29 hooked EVERY List-returning
    // TreeJNI method and mutated the result in place, but
    // TreeJNI returns Guava ImmutableList -- iterator.remove
    // throws, so nothing was ever filtered, while every
    // string/int/enum/tree list in IG paid reflective isAd
    // probing (sponsor_tags presence alone could have
    // emptied normal lists had removal worked). Now: only
    // the four tree-list getters, strict boolean is_ad /
    // is_sponsored only (no sponsor_tags presence, no unit
    // enum), filtered copy via setResult, never empty-out
    // a non-empty list (false-positive / pagination guard).
    //
    // 1.6bug32 audit: bug31 still had silent-failure gates.
    // (a) Optional-wrapped results were dropped by the
    // instanceof List check (459 dex returns ImmutableList
    // directly, but unwrap defensively and rewrap in the
    // same Optional type; a failed rewrap is counted and
    // logged, never swallowed).
    // (b) Elements are usually NOT TreeJNI: IG 459 Media
    // (X.09am) extends Object, a dict whose fields are read
    // through (int hash)->boolean accessors, so the
    // isInstance(first) gate skipped every media list.
    // Probe dict elements by hash, validating each accessor
    // once per class against a nonsense field hash (an
    // accessor that answers true/non-null for a field that
    // cannot exist is not field-keyed and is excluded).
    // (c) Nested ads: feed/clips wrappers carry the ad
    // Media under "media"/"ad_media"; probe one nested
    // level through (int)->Object accessors / getTreeValue.
    // (d) copyOf failures were swallowed by the outer catch
    // (e.g. kept list containing nulls, or a result class
    // without copyOf): fall back copyOf(ImmutableList),
    // then a plain ArrayList only when the original was
    // not an ImmutableList (a caller checkcast to
    // ImmutableList must never be fed an ArrayList), else
    // keep the original and log+count it.
    // (e) No counters: diag could not tell "never called"
    // from "called, no ads" from "ads seen, copy failed".
    // Counters below ride the 30s heartbeat diag.
    // (f) Tax: per-field+element-class verdict cache. A
    // field whose elements have no ad accessor at all
    // (video_versions, carousel_media, ...) early-exits on
    // later calls after one identity-class check, instead
    // of iterating and probing every element every time.
    private static volatile java.lang.reflect.Method treeOptBoolMethod;
    private static volatile java.lang.reflect.Method treeBoolMethod;
    private static volatile java.lang.reflect.Method treeValueMethod;
    private static volatile Class<?> treeJniClass;
    private static final java.util.concurrent.atomic.AtomicInteger
            pandoCalls = new java.util.concurrent.atomic.AtomicInteger();
    private static final java.util.concurrent.atomic.AtomicInteger
            pandoLists = new java.util.concurrent.atomic.AtomicInteger();
    private static final java.util.concurrent.atomic.AtomicInteger
            pandoAdSeen = new java.util.concurrent.atomic.AtomicInteger();
    private static final java.util.concurrent.atomic.AtomicInteger
            pandoNestedAd = new java.util.concurrent.atomic.AtomicInteger();
    private static final java.util.concurrent.atomic.AtomicInteger
            pandoOptional = new java.util.concurrent.atomic.AtomicInteger();
    private static final java.util.concurrent.atomic.AtomicInteger
            pandoCopyFail = new java.util.concurrent.atomic.AtomicInteger();
    private static final java.util.concurrent.atomic.AtomicInteger
            pandoAllAd = new java.util.concurrent.atomic.AtomicInteger();
    private static final java.util.concurrent.atomic.AtomicInteger
            pandoSkippedField =
            new java.util.concurrent.atomic.AtomicInteger();
    // element class -> validated (int)->boolean accessors;
    // empty list = class has no ad accessor (early exit).
    private static final java.util.concurrent.ConcurrentHashMap
            <Class<?>, java.util.List<java.lang.reflect.Method>>
            dictBoolAccessors = new java.util.concurrent
                    .ConcurrentHashMap<Class<?>,
                    java.util.List<java.lang.reflect.Method>>();
    private static final java.util.concurrent.ConcurrentHashMap
            <Class<?>, java.util.List<java.lang.reflect.Method>>
            dictObjectAccessors = new java.util.concurrent
                    .ConcurrentHashMap<Class<?>,
                    java.util.List<java.lang.reflect.Method>>();
    // "method|field|elementClass" -> probeable?
    private static final java.util.concurrent.ConcurrentHashMap
            <String, Boolean> pandoFieldProbeable =
            new java.util.concurrent.ConcurrentHashMap<String, Boolean>();
    // Element -> ad kind verdict; feed lists are re-read on
    // every bind, probing must not repeat per read.
    private static final java.util.WeakHashMap<Object, Integer>
            pandoVerdicts = new java.util.WeakHashMap<Object, Integer>();
    private static final int PANDO_NONSENSE_HASH =
            "zen_no_such_field_9f3b".hashCode();
    private static final String[] PANDO_NESTED_KEYS =
            {"media", "ad_media", "clips_item", "item"};
    // 1.6bug37 (IG 459 exact-package audit): XDTMediaDict
    // (X.09am) has NO is_ad / is_sponsored field at all --
    // that is why adSeen stayed 0 while Binance Reels ads
    // leaked (diag 12-17 17:50, calls=9 lists=2 adSeen=0).
    // Its ad proof fields are: injected (bool),
    // boosted_by_sponsor / is_currently_promoting_by_sponsor
    // (bool), ad_metadata / ad_tag / ctm_ads_info /
    // multi_ads_info / ad_preview_config (object, null on
    // organic). sponsor_tags alone is NOT proof (branded
    // organic posts carry it) and stays unused. Reels ads
    // additionally arrive via ClipsSponsoredContent
    // injection, not the organic tree list at all; see
    // installClipsAdBlockSeed below.
    // 1.7fix3 (2026-12-24): Zen leaked a label-less Reels
    // ad (wellspringw1sp copper-bull, 04:37); diag showed
    // pando adSeen=0, clips fetch blocked, inject never
    // fired, reels scan no-label. Dex audit of XDTMediaDict
    // (X.09am, classes.dex): its field-name switch carries
    // many more ad-only fields than bug37 used. Added
    // below only fields whose name is ad/commercial-only
    // (null/false on organic): paid-partnership/affiliate
    // bools (their labels are already kind-1 hides) and
    // ad_* info objects. Ambiguous fields stay OUT:
    // commerciality_status, moment_ads_type,
    // boosted_status, sponsor_tags, product_tags,
    // has_non_bim_ads, should_request_ads (probe-only,
    // see probeCurrentMediaAdFields).
    private static final String[] PANDO_BOOL_PROOF =
            {"is_ad", "is_sponsored", "injected",
             "boosted_by_sponsor",
             "is_currently_promoting_by_sponsor",
             "is_paid_partnership", "is_affiliate_post"};
    private static final String[] PANDO_OBJ_PROOF =
            {"ad_metadata", "ad_tag", "ctm_ads_info",
             "multi_ads_info", "ad_preview_config",
             "ad_action", "ad_disclaimer_info",
             "ad_intent_aware_ads_info",
             "ad_product_destination", "ad_request_id",
             "ads_navigation_delay_info",
             "iaa_single_ad_format_info",
             "lead_gen_card_info",
             "leadgen_question_card_info",
             "offsite_lead_ads_info",
             "prefetched_ads_cache_info",
             "related_ads_pivots_media_info",
             "revshare_media_ads_info",
             "ig_ads_iab_screenshot_data_list",
             "affiliate_info",
             "branded_content_project_metadata",
             // 1.7fix3: Threads cross-promo card in feed
             // (Zen 04:53, header Threads + joined-count);
             // dex: THREADS_IN_FEED_UNIT unit +
             // threads_in_feed_unit dict field, null organic.
             "threads_in_feed_unit",
             "threads_in_feed_unit_muse",
             "ig_muse_threads_in_feed_unit",
             "ig_threads_in_end_of_feed_unit"};
    private static final java.util.concurrent.atomic.AtomicInteger
            pandoProofBool = new java.util.concurrent.atomic.AtomicInteger();
    private static final java.util.concurrent.atomic.AtomicInteger
            pandoProofObj = new java.util.concurrent.atomic.AtomicInteger();
    private static final java.util.concurrent.atomic.AtomicInteger
            clipsInjectBlocked =
            new java.util.concurrent.atomic.AtomicInteger();
    private static final java.util.concurrent.atomic.AtomicInteger
            clipsFetchBlocked =
            new java.util.concurrent.atomic.AtomicInteger();
    private static final java.util.concurrent.atomic.AtomicInteger
            viewSkipRv = new java.util.concurrent.atomic.AtomicInteger();
    private static final java.util.concurrent.atomic.AtomicInteger
            viewSkipSwipe = new java.util.concurrent.atomic.AtomicInteger();
    private static final java.util.Set<String> pandoListFieldsSeen =
            java.util.Collections.synchronizedSet(
                    new java.util.HashSet<String>());

    private static String pandoStats() {
        return "pando calls=" + pandoCalls.get()
                + " lists=" + pandoLists.get()
                + " adSeen=" + pandoAdSeen.get()
                + " nested=" + pandoNestedAd.get()
                + " removed=" + pandoRemoved.get()
                + " optional=" + pandoOptional.get()
                + " copyFail=" + pandoCopyFail.get()
                + " allAd=" + pandoAllAd.get()
                + " fieldSkip=" + pandoSkippedField.get()
                + " proofBool=" + pandoProofBool.get()
                + " proofObj=" + pandoProofObj.get()
                + " clipsInjectWouldBlock=" + clipsInjectBlocked.get()
                + " clipsFetchWouldBlock=" + clipsFetchBlocked.get()
                + " viewSkipRv=" + viewSkipRv.get()
                + " viewSkipSwipe=" + viewSkipSwipe.get()
                + " midcardBlocked=" + midcardBlocked.get();
    }

    // Validated (int)->boolean / (int)->Object accessors of
    // a dict class, discovered on first sight of an instance.
    private static java.util.List<java.lang.reflect.Method>
            dictAccessors(Object el, boolean wantBoolean) {
        java.util.concurrent.ConcurrentHashMap<Class<?>,
                java.util.List<java.lang.reflect.Method>> cache =
                wantBoolean ? dictBoolAccessors : dictObjectAccessors;
        Class<?> cls = el.getClass();
        java.util.List<java.lang.reflect.Method> hit = cache.get(cls);
        if (hit != null) return hit;
        java.util.List<java.lang.reflect.Method> found =
                new ArrayList<java.lang.reflect.Method>();
        try {
            for (java.lang.reflect.Method m : cls.getMethods()) {
                if (java.lang.reflect.Modifier.isStatic(
                        m.getModifiers())) continue;
                if (m.getParameterTypes().length != 1
                        || m.getParameterTypes()[0] != int.class)
                    continue;
                Class<?> rt = m.getReturnType();
                if (wantBoolean) {
                    if (rt != boolean.class && rt != Boolean.class)
                        continue;
                } else {
                    if (rt.isPrimitive() || rt == String.class
                            || Number.class.isAssignableFrom(rt)
                            || rt == Boolean.class
                            || java.util.Collection.class
                                    .isAssignableFrom(rt)
                            || rt.isEnum()) continue;
                }
                try {
                    m.setAccessible(true);
                    // Field-keyed accessors answer false/null
                    // for a field that cannot exist.
                    Object probe = m.invoke(el,
                            Integer.valueOf(PANDO_NONSENSE_HASH));
                    if (wantBoolean
                            ? Boolean.TRUE.equals(probe)
                            : probe != null) continue;
                    found.add(m);
                } catch (Throwable ignored) {}
            }
        } catch (Throwable ignored) {}
        java.util.List<java.lang.reflect.Method> prev =
                cache.putIfAbsent(cls, found);
        return prev != null ? prev : found;
    }

    private static boolean treeBoolField(Object tree, String field) {
        try {
            java.lang.reflect.Method opt = treeOptBoolMethod;
            if (opt != null) {
                return Boolean.TRUE.equals(opt.invoke(tree, field));
            }
            java.lang.reflect.Method m = treeBoolMethod;
            return m != null
                    && Boolean.TRUE.equals(m.invoke(tree, field));
        } catch (Throwable ignored) {
            return false;
        }
    }

    // Strict ad proof for one list element, depth<=1 nest.
    // Returns 0=not proven, 1=direct, 2=nested.
    private static int adElementKind(Object el, int depth) {
        if (el == null) return 0;
        if (depth == 0) {
            synchronized (pandoVerdicts) {
                Integer v = pandoVerdicts.get(el);
                if (v != null) return v.intValue();
            }
            int kind = adElementKindInner(el, 0);
            synchronized (pandoVerdicts) {
                pandoVerdicts.put(el, Integer.valueOf(kind));
            }
            return kind;
        }
        return adElementKindInner(el, depth);
    }

    private static int adElementKindInner(Object el, int depth) {
        try {
            if (treeJniClass != null && treeJniClass.isInstance(el)) {
                for (String f : PANDO_BOOL_PROOF) {
                    if (treeBoolField(el, f)) {
                        pandoProofBool.incrementAndGet();
                        return depth == 0 ? 1 : 2;
                    }
                }
                if (treeValueMethod != null) {
                    for (String f : PANDO_OBJ_PROOF) {
                        try {
                            if (treeValueMethod.invoke(el, f,
                                    treeJniClass) != null) {
                                pandoProofObj.incrementAndGet();
                                return depth == 0 ? 1 : 2;
                            }
                        } catch (Throwable ignored) {}
                    }
                }
                if (depth == 0 && treeValueMethod != null) {
                    for (String key : PANDO_NESTED_KEYS) {
                        try {
                            Object nested = treeValueMethod.invoke(
                                    el, key, treeJniClass);
                            if (nested != null && nested != el
                                    && adElementKind(nested, 1) != 0)
                                return 2;
                        } catch (Throwable ignored) {}
                    }
                }
                return 0;
            }
            // Dict element (e.g. Media X.09am): (int)->boolean
            // by field-name hash, same hashes the generic
            // tree access layer already relies on.
            for (java.lang.reflect.Method m
                    : dictAccessors(el, true)) {
                for (String f : PANDO_BOOL_PROOF) {
                    try {
                        if (Boolean.TRUE.equals(m.invoke(el,
                                Integer.valueOf(f.hashCode())))) {
                            pandoProofBool.incrementAndGet();
                            return depth == 0 ? 1 : 2;
                        }
                    } catch (Throwable ignored) {}
                }
            }
            for (java.lang.reflect.Method m
                    : dictAccessors(el, false)) {
                for (String f : PANDO_OBJ_PROOF) {
                    try {
                        Object v = m.invoke(el,
                                Integer.valueOf(f.hashCode()));
                        if (v != null && !(v instanceof String)
                                && !(v instanceof Number)
                                && !(v instanceof Boolean)
                                && !(v instanceof
                                        java.util.Collection)
                                && !(v instanceof java.util.Map)) {
                            pandoProofObj.incrementAndGet();
                            return depth == 0 ? 1 : 2;
                        }
                    } catch (Throwable ignored) {}
                }
            }
            if (depth == 0) {
                for (java.lang.reflect.Method m
                        : dictAccessors(el, false)) {
                    for (String key : PANDO_NESTED_KEYS) {
                        try {
                            Object nested = m.invoke(el,
                                    Integer.valueOf(key.hashCode()));
                            if (nested != null && nested != el
                                    && !(nested instanceof String)
                                    && !(nested instanceof Number)
                                    && !(nested instanceof Boolean)
                                    && !(nested instanceof
                                            java.util.Collection)
                                    && adElementKind(nested, 1) != 0)
                                return 2;
                        } catch (Throwable ignored) {}
                    }
                }
            }
        } catch (Throwable ignored) {}
        return 0;
    }

    private static boolean elementProbeable(Object el) {
        if (el == null) return false;
        if (treeJniClass != null && treeJniClass.isInstance(el))
            return true;
        return !dictAccessors(el, true).isEmpty()
                || !dictAccessors(el, false).isEmpty();
    }

    // Unwrap java.util.Optional / Guava Optional reflectively.
    // Returns inner value, or null when res is not an Optional
    // (or is an empty one; caller distinguishes via isOptional).
    private static boolean isOptionalLike(Object res) {
        if (res == null) return false;
        String n = res.getClass().getName();
        return "java.util.Optional".equals(n)
                || n.endsWith(".Optional")
                || n.contains("$Optional");
    }

    private static Object optionalInner(Object res) {
        try {
            Object present = res.getClass()
                    .getMethod("isPresent").invoke(res);
            if (!Boolean.TRUE.equals(present)) return null;
            return res.getClass().getMethod("get").invoke(res);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static Object optionalWrap(Object origOptional,
            Object inner) {
        Class<?> cls = origOptional.getClass();
        for (String name : new String[]{"ofNullable", "of"}) {
            try {
                return cls.getMethod(name, Object.class)
                        .invoke(null, inner);
            } catch (Throwable ignored) {}
        }
        return null;
    }

    
    // 1.7fix38 data-layer probe: view collapse is safe-mode
    // (normal posts intact, ad media leaks). Before any
    // data-layer removal, prove which proof fields actually
    // hit on feed list elements and whether organic elements
    // ever carry them. Probe only: log, never remove here.
    private static final java.util.concurrent.atomic.AtomicInteger
            pandoProbeLogged =
            new java.util.concurrent.atomic.AtomicInteger();
    private static final java.util.concurrent.atomic.AtomicInteger
            pandoProbeElements =
            new java.util.concurrent.atomic.AtomicInteger();
    private static final java.util.concurrent.atomic.AtomicInteger
            pandoProbeHits =
            new java.util.concurrent.atomic.AtomicInteger();

    private static String adFieldsSetOf(Object el) {
        StringBuilder set = new StringBuilder();
        try {
            if (treeJniClass != null && treeJniClass.isInstance(el)) {
                for (String f : PANDO_BOOL_PROOF)
                    if (treeBoolField(el, f)) {
                        if (set.length() > 0) set.append(',');
                        set.append(f).append("=true");
                    }
                if (treeValueMethod != null)
                    for (String f : PANDO_OBJ_PROOF) {
                        try {
                            if (treeValueMethod.invoke(el, f,
                                    treeJniClass) != null) {
                                if (set.length() > 0) set.append(',');
                                set.append(f);
                            }
                        } catch (Throwable ignored) {}
                    }
                return set.toString();
            }
            for (java.lang.reflect.Method m : dictAccessors(el, true))
                for (String f : PANDO_BOOL_PROOF) {
                    try {
                        if (Boolean.TRUE.equals(m.invoke(el,
                                Integer.valueOf(f.hashCode())))) {
                            if (set.length() > 0) set.append(',');
                            set.append(f).append("=true");
                        }
                    } catch (Throwable ignored) {}
                }
            for (java.lang.reflect.Method m : dictAccessors(el, false))
                for (String f : PANDO_OBJ_PROOF) {
                    try {
                        Object v = m.invoke(el,
                                Integer.valueOf(f.hashCode()));
                        if (v != null && !(v instanceof String)
                                && !(v instanceof Number)
                                && !(v instanceof Boolean)
                                && !(v instanceof java.util.Collection)
                                && !(v instanceof java.util.Map)) {
                            if (set.length() > 0) set.append(',');
                            set.append(f);
                        }
                    } catch (Throwable ignored) {}
                }
        } catch (Throwable ignored) {}
        return set.toString();
    }

    private static void installPandoAdFilter() {
        if (pandoFilterInstalled) return;
        try {
            Class<?> tree = Class.forName("com.facebook.pando.TreeJNI",
                    false, loader);
            treeJniClass = tree;
            try {
                treeOptBoolMethod = tree.getMethod(
                        "getOptionalBooleanValue", String.class);
            } catch (Throwable ignored) {}
            treeBoolMethod = tree.getMethod("getBooleanValue",
                    String.class);
            try {
                treeValueMethod = tree.getMethod("getTreeValue",
                        String.class, Class.class);
            } catch (Throwable ignored) {}
            String[] names = {"getTreeList", "getOptionalTreeList",
                    "getTreeListByHashCode",
                    "getOptionalTreeListByHashCode"};
            int hooked = 0;
            for (final String name : names) {
                try {
                    XposedBridge.hookAllMethods(tree, name,
                            new XC_MethodHook() {
                        @Override protected void afterHookedMethod(
                                MethodHookParam param) {
                            pandoCalls.incrementAndGet();
                            try {
                                Object res = param.getResult();
                                boolean optional = false;
                                if (!(res instanceof java.util.List)
                                        && isOptionalLike(res)) {
                                    Object inner = optionalInner(res);
                                    if (!(inner instanceof
                                            java.util.List)) return;
                                    optional = true;
                                    pandoOptional.incrementAndGet();
                                    res = inner;
                                }
                                if (!(res instanceof java.util.List))
                                    return;
                                java.util.List<?> list =
                                        (java.util.List<?>) res;
                                int size = list.size();
                                if (size == 0 || size > 1000) return;
                                Object first = null;
                                for (Object o : list) {
                                    if (o != null) { first = o; break; }
                                }
                                if (first == null) return;
                                // Field-name early exit: a field
                                // whose element class has no ad
                                // accessor is not re-probed.
                                String fieldKey = name + "|"
                                        + pandoFieldArg(param) + "|"
                                        + first.getClass().getName();
                                Boolean probeable =
                                        pandoFieldProbeable.get(fieldKey);
                                if (probeable == null) {
                                    // Mixed lists: one probeable
                                    // element class anywhere makes
                                    // the field worth probing.
                                    boolean any = false;
                                    java.util.HashSet<Class<?>> seen =
                                            new java.util
                                                    .HashSet<Class<?>>();
                                    for (Object o : list) {
                                        if (o == null || !seen.add(
                                                o.getClass())) continue;
                                        if (elementProbeable(o)) {
                                            any = true;
                                            break;
                                        }
                                    }
                                    probeable = Boolean.valueOf(any);
                                    pandoFieldProbeable.putIfAbsent(
                                            fieldKey, probeable);
                                }
                                if (!probeable.booleanValue()) {
                                    pandoSkippedField
                                            .incrementAndGet();
                                    return;
                                }
                                pandoLists.incrementAndGet();
                                // 1.6bug37: prove which tree
                                // lists actually reach the
                                // filter (field + element
                                // class, once each, capped).
                                if (pandoListFieldsSeen.size() < 40
                                        && pandoListFieldsSeen.add(
                                                fieldKey)) {
                                    diag("adblock pando list field="
                                            + pandoFieldArg(param)
                                            + " method=" + name
                                            + " size=" + size
                                            + " el=" + first.getClass()
                                                    .getName());
                                }
                                java.util.List<Object> kept = null;
                                int removed = 0;
                                for (int i = 0; i < size; i++) {
                                    Object o = list.get(i);
                                    int kind = o == null ? 0
                                            : adElementKind(o, 0);
                                    if (o != null && PROBE_MODE) {
                                        pandoProbeElements
                                                .incrementAndGet();
                                        String set = kind != 0
                                                ? adFieldsSetOf(o) : "";
                                        if (kind != 0)
                                            pandoProbeHits
                                                    .incrementAndGet();
                                        int pl = pandoProbeLogged.get();
                                        if ((kind != 0 || pl < 30)
                                                && pl < 200
                                                && pandoProbeLogged
                                                    .incrementAndGet()
                                                    <= 200)
                                            diag("adblock pando-probe"
                                                + " ver=1.7fix45 field="
                                                + pandoFieldArg(param)
                                                + " method=" + name
                                                + " idx=" + i
                                                + "/" + size
                                                + " el=" + o.getClass()
                                                        .getName()
                                                + " kind=" + kind
                                                + " fields=[" + set
                                                + "] elems="
                                                + pandoProbeElements
                                                        .get()
                                                + " hits="
                                                + pandoProbeHits.get());
                                    }
                                    if (kind != 0) {
                                        removed++;
                                        pandoAdSeen.incrementAndGet();
                                        if (kind == 2)
                                            pandoNestedAd
                                                    .incrementAndGet();
                                        if (kept == null) {
                                            kept = new ArrayList<Object>(
                                                    size);
                                            for (int j = 0; j < i; j++)
                                                kept.add(list.get(j));
                                        }
                                    } else if (kept != null) {
                                        kept.add(o);
                                    }
                                }
                                if (removed == 0 || kept == null) return;
                                if (kept.isEmpty()) {
                                    int n = pandoAllAd
                                            .incrementAndGet();
                                    if (n <= 5 || n % 20 == 0)
                                        diag("adblock pando all-ad list"
                                                + " kept size=" + size
                                                + " method=" + name);
                                    return;
                                }
                                Object filtered = immutableCopy(
                                        res, kept);
                                if (filtered == null) {
                                    int n = pandoCopyFail
                                            .incrementAndGet();
                                    if (n <= 5 || n % 20 == 0)
                                        diag("adblock pando copyOf"
                                                + " failed, original kept"
                                                + " method=" + name
                                                + " size=" + size
                                                + " removed=" + removed
                                                + " resClass="
                                                + res.getClass().getName());
                                    return;
                                }
                                if (optional) {
                                    Object wrapped = optionalWrap(
                                            param.getResult(), filtered);
                                    if (wrapped == null) {
                                        int n = pandoCopyFail
                                                .incrementAndGet();
                                        if (n <= 5 || n % 20 == 0)
                                            diag("adblock pando optional"
                                                    + " rewrap failed,"
                                                    + " original kept"
                                                    + " method=" + name);
                                        return;
                                    }
                                    filtered = wrapped;
                                }
                                param.setResult(filtered);
                                int total = pandoRemoved
                                        .addAndGet(removed);
                                if (total <= 5 || total % 20 == 0)
                                    diag("adblock pando removed="
                                            + removed + " total="
                                            + total + " method=" + name
                                            + " " + pandoStats());
                            } catch (Throwable t) {
                                int n = pandoCopyFail
                                        .incrementAndGet();
                                if (n <= 5)
                                    diag("adblock pando hook error"
                                            + " method=" + name
                                            + ": " + t);
                            }
                        }
                    });
                    hooked++;
                } catch (Throwable t) {
                    diag("adblock pando hook failed " + name
                            + ": " + t);
                }
            }
            pandoFilterInstalled = hooked > 0;
            diag("adblock pando filter installed=" + hooked
                    + " optBool=" + (treeOptBoolMethod != null)
                    + " treeValue=" + (treeValueMethod != null));
        } catch (Throwable t) {
            diag("adblock pando filter failed: " + t);
        }
    }


    // 1.6bug37: Reels ads are NOT in the organic Pando
    // list. IG 459 exact-package audit: they are fetched
    // separately (ClipsSponsoredContentFetcher X.0CKn,
    // A0Z = fetchSponsoredContent, 14 params -> boolean)
    // and injected into the clips list by
    // ClipsSponsoredContentInjector X.0COn (EAD =
    // inject(rlQ,07Iq,05fg,int)->Integer position, GlX =
    // pushupInjectedItems) and the in-stream variant
    // X.0CZp (EAD, "ClipsInStreamSponsoredContentInjector"
    // strings). Seed names verified in 459.0.0.47.68 and
    // gated on exact method shapes (same pattern as copy
    // hook seed X.0R8h): on shape mismatch nothing
    // installs for that class (fail-open, diag says so).
    //
    // 1.6bug38: bug37 BLOCKED here (EAD setResult(null),
    // GlX setResult(null), A0Z setResult(FALSE)) and Zen's
    // IG crashed while scrolling: diag 12-17 18:03:28
    // "clips inject blocked #1", 18:03:38 process restart
    // (init again); second run 18:03:59 inject blocked #1
    // then diag ends, crash reported. Fetcher never fired
    // (clipsFetchBlocked=0), so the injector hooks are the
    // suspects -- most likely EAD's null return being
    // unboxed / used as a position by the caller. The
    // bug37 comment "null = not inserted" was an
    // unverified assumption. No-crash beats ad-blocking:
    // all three hooks are now OBSERVE-ONLY (count + diag
    // would-block, plus the real return value read in
    // afterHook). They never setResult and never touch
    // args. Do not re-enable blocking, and do not guess
    // sentinel returns (-1 etc.), until observe diag
    // proves what EAD/A0Z return on their own and the
    // crash diag below confirms the bug37 stack.
    private static volatile boolean clipsAdBlockInstalled;

    private static boolean shapeIs(Method m, String name,
            int params, Class<?> ret) {
        return m.getName().equals(name)
                && m.getParameterTypes().length == params
                && m.getReturnType() == ret;
    }

    private static synchronized void installClipsAdBlockSeed() {
        if (clipsAdBlockInstalled) return;
        clipsAdBlockInstalled = true;
        int hooked = 0;
        // Injectors: EAD returns insertion position Integer.
        // Whether null is a legal "not inserted" return is
        // UNVERIFIED (bug37 crash, see above): observe-only.
        for (String clsName : new String[]{"X.0COn", "X.0CZp"}) {
            try {
                Class<?> cls = Class.forName(clsName, false, loader);
                Method ead = null, glx = null;
                for (Method m : cls.getDeclaredMethods()) {
                    if (shapeIs(m, "EAD", 4, Integer.class)
                            && m.getParameterTypes()[3] == int.class)
                        ead = m;
                    if (shapeIs(m, "GlX", 6, void.class)
                            && m.getParameterTypes()[0] == String.class
                            && java.util.List.class.isAssignableFrom(
                                    m.getParameterTypes()[1]))
                        glx = m;
                }
                if (ead == null) {
                    diag("adblock clips injector seed shape miss "
                            + clsName);
                    continue;
                }
                final String seedCls = clsName;
                XposedBridge.hookAllMethods(cls, "EAD", new XC_MethodHook() {
                    private final ThreadLocal<Integer> seq =
                            new ThreadLocal<Integer>();
                    @Override protected void beforeHookedMethod(
                            MethodHookParam param) {
                        try {
                            if (param.args == null
                                    || param.args.length != 4) return;
                            int n = clipsInjectBlocked
                                    .incrementAndGet();
                            seq.set(Integer.valueOf(n));
                            // 1.6bug40: dex-verified native
                            // rejection code 6 =
                            // AD_POSITION_IS_PASSED. Caller
                            // invalidates candidate, no
                            // pushup, no retry. null NPEs,
                            // 0 lies success.
                            param.setResult(Integer.valueOf(6));
                            if (n <= 5 || n % 20 == 0)
                                diag("adblock clips inject"
                                        + " blocked6 #" + n
                                        + " " + seedCls
                                        + " " + pandoStats());
                        } catch (Throwable ignored) {}
                    }
                    @Override protected void afterHookedMethod(
                            MethodHookParam param) {
                        try {
                            Integer n = seq.get();
                            seq.remove();
                            if (n == null) return;
                            int v = n.intValue();
                            if (v <= 5 || v % 20 == 0)
                                diag("adblock clips inject"
                                        + " observe result #" + v
                                        + " " + seedCls + " EAD="
                                        + param.getResult()
                                        + (param.hasThrowable()
                                                ? " threw="
                                                        + param.getThrowable()
                                                : ""));
                        } catch (Throwable ignored) {}
                    }
                });
                hooked++;
                if (glx != null) {
                    XposedBridge.hookAllMethods(cls, "GlX", new XC_MethodHook() {
                        @Override protected void beforeHookedMethod(
                                MethodHookParam param) {
                            try {
                                if (param.args == null
                                        || param.args.length != 6)
                                    return;
                                int n = clipsInjectBlocked
                                        .incrementAndGet();
                                param.setResult(null);
                                if (n <= 5 || n % 20 == 0)
                                    diag("adblock clips pushup"
                                            + " blocked #" + n
                                            + " " + seedCls + " "
                                            + pandoStats());
                            } catch (Throwable ignored) {}
                        }
                    });
                    hooked++;
                }
            } catch (Throwable t) {
                diag("adblock clips injector seed failed "
                        + clsName + ": " + t);
            }
        }
        // Fetcher: A0Z fetchSponsoredContent -> boolean.
        // bug37 forced FALSE; it never fired in Zen's diag
        // (clipsFetchBlocked=0) so it is not the crash
        // suspect, but observe-only like the rest: no
        // unverified return-value forcing anywhere here.
        try {
            Class<?> cls = Class.forName("X.0CKn", false, loader);
            Method fetch = null;
            for (Method m : cls.getDeclaredMethods()) {
                if ((shapeIs(m, "A0Z", 14, boolean.class) || shapeIs(m, "A0Z", 15, boolean.class))
                        && m.getParameterTypes()[3] == String.class
                        && java.util.List.class.isAssignableFrom(
                                m.getParameterTypes()[5])
                        && java.util.Map.class.isAssignableFrom(
                                m.getParameterTypes()[7]))
                    fetch = m;
            }
            if (fetch == null) {
                diag("adblock clips fetcher seed shape miss X.0CKn");
            } else {
                XposedBridge.hookAllMethods(cls, "A0Z", new XC_MethodHook() {
                    private final ThreadLocal<Integer> seq =
                            new ThreadLocal<Integer>();
                    @Override protected void beforeHookedMethod(
                            MethodHookParam param) {
                        try {
                            if (param.args == null
                                    || param.args.length < 14)
                                return;
                            int n = clipsFetchBlocked
                                    .incrementAndGet();
                            seq.set(Integer.valueOf(n));
                            param.setResult(Boolean.FALSE);
                            if (n <= 5 || n % 20 == 0)
                                diag("adblock clips fetch"
                                        + " blocked #" + n
                                        + " " + pandoStats());
                        } catch (Throwable ignored) {}
                    }
                    @Override protected void afterHookedMethod(
                            MethodHookParam param) {
                        try {
                            Integer n = seq.get();
                            seq.remove();
                            if (n == null) return;
                            int v = n.intValue();
                            if (v <= 5 || v % 20 == 0)
                                diag("adblock clips fetch"
                                        + " observe result #" + v
                                        + " A0Z="
                                        + param.getResult()
                                        + (param.hasThrowable()
                                                ? " threw="
                                                        + param.getThrowable()
                                                : ""));
                        } catch (Throwable ignored) {}
                    }
                });
                hooked++;
            }
        } catch (Throwable t) {
            diag("adblock clips fetcher seed failed: " + t);
        }
        diag("adblock clips seed installed hooks=" + hooked
                + " observe-only");
    }

    // 1.7fix3: second injection path found in 459 dex --
    // ClipsMidcardInjector (X.0SOZ, classes14.dex) FtW(I,I)V
    // carries maybeInsertCachedMidcard / insertMidcard
    // purge strings; cached midcards bypass the fetcher
    // and the X.0COn/X.0CZp injectors (diag 12-24:
    // clipsFetchBlocked grew, clipsInjectWouldBlock=0,
    // ad still shown). FtW is void, so skipping it in
    // beforeHook is a safe no-insert. Shape-gated:
    // exact class + FtW(I,I)V or nothing installs.
    private static final java.util.concurrent.atomic.AtomicInteger
            midcardBlocked =
            new java.util.concurrent.atomic.AtomicInteger();
    private static volatile boolean midcardInstalled;

    private static synchronized void installMidcardBlock() {
        if (midcardInstalled) return;
        midcardInstalled = true;
        try {
            Class<?> cls = Class.forName("X.0SOZ", false, loader);
            Method ftw = null;
            for (Method m : cls.getDeclaredMethods()) {
                if (shapeIs(m, "FtW", 2, void.class)
                        && m.getParameterTypes()[0] == int.class
                        && m.getParameterTypes()[1] == int.class)
                    ftw = m;
            }
            if (ftw == null) {
                diag("adblock midcard seed shape miss X.0SOZ");
                return;
            }
            XposedBridge.hookAllMethods(cls, "FtW",
                    new XC_MethodHook() {
                @Override protected void beforeHookedMethod(
                        MethodHookParam param) {
                    try {
                        if (param.args == null
                                || param.args.length != 2) return;
                        int n = midcardBlocked.incrementAndGet();
                        param.setResult(null);
                        if (n <= 5 || n % 20 == 0)
                            diag("adblock midcard blocked #"
                                    + n + " " + pandoStats());
                    } catch (Throwable ignored) {}
                }
            });
            diag("adblock midcard seed installed X.0SOZ FtW");
        } catch (Throwable t) {
            diag("adblock midcard seed failed: " + t);
        }
    }

    // 1.7fix3 probe: the leaked ad carried no label and
    // never passed pando/injector, so which ad fields the
    // current Reels media actually carries is unproven.
    // On the 30s reels heartbeat, if the captured media
    // changed, log which candidate ad fields are set on
    // it (proof + ambiguous probe-only fields). Identity
    // cached: same media never re-probed, no list rescan.
    private static final String[] PROBE_BOOL_FIELDS =
            {"injected", "boosted_by_sponsor",
             "is_currently_promoting_by_sponsor",
             "is_paid_partnership", "is_affiliate_post",
             "is_affiliate_commission_eligible",
             "has_non_bim_ads", "should_request_ads",
             "ad_is_igwww_prod"};
    private static final String[] PROBE_OBJ_FIELDS =
            {"ad_metadata", "ad_tag", "ctm_ads_info",
             "multi_ads_info", "ad_preview_config",
             "ad_action", "ad_disclaimer_info",
             "ad_intent_aware_ads_info",
             "ad_product_destination", "ad_request_id",
             "ads_navigation_delay_info",
             "iaa_single_ad_format_info",
             "lead_gen_card_info",
             "leadgen_question_card_info",
             "offsite_lead_ads_info",
             "prefetched_ads_cache_info",
             "related_ads_pivots_media_info",
             "revshare_media_ads_info",
             "ig_ads_iab_screenshot_data_list",
             "affiliate_info",
             "branded_content_project_metadata",
             "commerciality_status", "moment_ads_type",
             "boosted_status", "boosted_post_id",
             "sponsor_tags", "product_tags",
             "ad_created_time", "last_ad_position",
             "server_gap_to_last_ad"};
    private static volatile Object lastProbedMedia;

    private static void probeCurrentMediaAdFields() {
        try {
            Object media = lastMedia;
            if (media == null || media == lastProbedMedia)
                return;
            lastProbedMedia = media;
            StringBuilder set = new StringBuilder();
            for (Method m : dictAccessors(media, true)) {
                for (String f : PROBE_BOOL_FIELDS) {
                    try {
                        if (Boolean.TRUE.equals(m.invoke(media,
                                Integer.valueOf(f.hashCode())))) {
                            if (set.length() > 0) set.append(',');
                            set.append(f).append("=true");
                        }
                    } catch (Throwable ignored) {}
                }
            }
            for (Method m : dictAccessors(media, false)) {
                for (String f : PROBE_OBJ_FIELDS) {
                    try {
                        Object v = m.invoke(media,
                                Integer.valueOf(f.hashCode()));
                        if (v != null) {
                            if (set.length() > 0) set.append(',');
                            set.append(f).append('=')
                               .append(v.getClass().getSimpleName());
                        }
                    } catch (Throwable ignored) {}
                }
            }
            diag("adblock probe ver=1.7fix45 media="
                    + media.getClass().getName()
                    + " id=" + mediaId(media)
                    + " adFieldsSet=["
                    + (set.length() == 0 ? "none" : set)
                    + "]");
        } catch (Throwable ignored) {}
    }

    // 1.6bug38 crash diag: bug37's IG crash left no stack
    // anywhere Zen could send us. Chain-wrap the default
    // uncaught-exception handler ONCE per IG process:
    // write the stack to ZenInstagramDiag, then always
    // call the previous handler (never swallow the crash,
    // never throw from here). diag() forwards by broadcast
    // to the module process; sendBroadcast hands the intent
    // to system_server synchronously, so the lines survive
    // the previous handler killing this process right after.
    // InstagramDiag truncates each line at 2000 chars, so
    // the stack is sent in <=1400-char chunks (cap ~11k,
    // top frames + cause chain head; truncation is marked).
    // Caveat: if IG later replaces the default handler
    // without chaining to the previous one, this never
    // fires -- absence of a crash line after a crash means
    // exactly that, not "no crash".
    private static final AtomicBoolean crashDiagInstalled =
            new AtomicBoolean(false);
    private static final AtomicBoolean crashDiagWriting =
            new AtomicBoolean(false);

    private static void installCrashDiag() {
        try {
            if (!crashDiagInstalled.compareAndSet(false, true))
                return;
            final Thread.UncaughtExceptionHandler prev =
                    Thread.getDefaultUncaughtExceptionHandler();
            Thread.setDefaultUncaughtExceptionHandler(
                    new Thread.UncaughtExceptionHandler() {
                        @Override
                        public void uncaughtException(
                                Thread thread, Throwable error) {
                            try {
                                writeCrashDiag(thread, error);
                            } catch (Throwable ignored) {
                            } finally {
                                try {
                                    if (prev != null)
                                        prev.uncaughtException(
                                                thread, error);
                                } catch (Throwable ignored) {
                                }
                            }
                        }
                    });
            diag("crash diag installed prev="
                    + (prev == null ? "null"
                            : prev.getClass().getName()));
        } catch (Throwable t) {
            try {
                diag("crash diag install failed: " + t);
            } catch (Throwable ignored) {
            }
        }
    }

    private static void writeCrashDiag(Thread thread,
            Throwable error) {
        // One crash report per process; a second crash while
        // writing (or after) goes straight to prev handler.
        if (!crashDiagWriting.compareAndSet(false, true))
            return;
        String stack;
        try {
            java.io.StringWriter sw = new java.io.StringWriter();
            java.io.PrintWriter pw = new java.io.PrintWriter(sw);
            if (error != null) error.printStackTrace(pw);
            pw.flush();
            stack = sw.toString();
        } catch (Throwable t) {
            stack = String.valueOf(error);
        }
        boolean truncated = stack.length() > 11200;
        if (truncated) stack = stack.substring(0, 11200);
        String head = "crash diag thread="
                + (thread == null ? "?"
                        : thread.getName())
                + " error=" + error
                + (truncated ? " stack-truncated" : "");
        int chunk = 1400;
        int parts = Math.max(1,
                (stack.length() + chunk - 1) / chunk);
        for (int i = 0; i < parts; i++) {
            int from = i * chunk;
            int to = Math.min(stack.length(), from + chunk);
            diag(head + " part " + (i + 1) + "/" + parts
                    + "\n" + stack.substring(from, to));
        }
    }

    // Field identity of a tree-list call: String name arg or
    // int hash arg, whichever the overload carries.
    private static String pandoFieldArg(
            XC_MethodHook.MethodHookParam param) {
        try {
            if (param.args != null) {
                for (Object a : param.args) {
                    if (a instanceof String) return (String) a;
                    if (a instanceof Integer)
                        return "#" + a;
                }
            }
        } catch (Throwable ignored) {}
        return "?";
    }

    // Filtered copy in a type the caller can checkcast to.
    // Declared return is Guava ImmutableList; an ArrayList
    // there would ClassCastException in IG. Only when the
    // original was not immutable is a plain ArrayList safe
    // (and necessary when kept contains nulls, which Guava
    // copyOf rejects). Null = could not copy; caller logs.
    private static Object immutableCopy(Object res,
            java.util.List<Object> kept) {
        boolean keptHasNull = kept.contains(null);
        if (!keptHasNull) {
            try {
                return res.getClass()
                        .getMethod("copyOf",
                                java.util.Collection.class)
                        .invoke(null, kept);
            } catch (Throwable ignored) {}
            try {
                Class<?> imm = Class.forName(
                        "com.google.common.collect.ImmutableList",
                        false, loader);
                return imm.getMethod("copyOf",
                        java.util.Collection.class)
                        .invoke(null, kept);
            } catch (Throwable ignored) {}
        }
        String resName = res.getClass().getName();
        if (!resName.contains("ImmutableList")) {
            return new ArrayList<Object>(kept);
        }
        return null;
    }

    // 1.6bug29: never synthetic-swipe while Zen is touching /
    // just scrolled; our swipeUp dispatches on the root view
    // directly and bypasses Activity, so this only sees real
    // user touches.
    private static volatile long lastUserTouchAt;
    private static volatile long lastUserTouchUpAt;
    private static volatile boolean userFingerDown;
    // 1.6bug39: skip only when gesture ended + settled.
    private static boolean userGestureSettled(long quietMs) {
        long now = System.currentTimeMillis();
        return !userFingerDown
                && now - lastUserTouchUpAt >= quietMs
                && now - lastUserTouchAt >= quietMs;
    }

    private static void installUserTouchGuard() {
        try {
            XposedHelpers.findAndHookMethod(Activity.class,
                    "dispatchTouchEvent", android.view.MotionEvent.class,
                    new XC_MethodHook() {
                        @Override protected void beforeHookedMethod(
                                MethodHookParam param) {
                            try {
                                android.view.MotionEvent ev =
                                        (android.view.MotionEvent)
                                                param.args[0];
                                int a = ev.getActionMasked();
                                if (a == android.view.MotionEvent.ACTION_DOWN) {
                                    userFingerDown = true;
                                    lastUserTouchAt =
                                            System.currentTimeMillis();
                                } else if (a == android.view.MotionEvent
                                                .ACTION_MOVE) {
                                    lastUserTouchAt =
                                            System.currentTimeMillis();
                                } else if (a == android.view.MotionEvent
                                                .ACTION_UP
                                        || a == android.view.MotionEvent
                                                .ACTION_CANCEL) {
                                    userFingerDown = false;
                                    lastUserTouchUpAt =
                                            System.currentTimeMillis();
                                    lastUserTouchAt = lastUserTouchUpAt;
                                }
                            } catch (Throwable ignored) {}
                        }
                    });
        } catch (Throwable t) {
            diag("user touch guard failed: " + t);
        }
    }

    private static synchronized void startDiscovery() {
        if (scanDone) return;
        scanDone = true;
        new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    discover();
                } catch (Throwable t) {
                    log("discovery failed: " + t);
                    diag("discovery failed: " + t);
                }
            }
        }, "zen-ig-discovery").start();
    }

    // 1.6bug11: dex scan of 36 dex takes ~14s; diag 19:44 menu
    // opened at +13s, hooks installed after feed bind, so no
    // tree read ever fired and candidates stayed 0. Fast path:
    // seed class name verified from the 459.0.0.47.68 package
    // (X.09am) + on-disk cache of the last scan result, keyed
    // by IG versionCode. Hooks install in ms; full scan only
    // when seed/cache miss (new IG version).
    private static boolean tryFastDiscovery() {
        String[] seeds = {"X.09am"};
        java.util.List<String> names = new ArrayList<String>();
        Context ctx = appContext();
        long vc = -1;
        try {
            if (ctx != null) {
                vc = ctx.getPackageManager()
                        .getPackageInfo(IG_PKG, 0).versionCode;
                File f = new File(ctx.getFilesDir(),
                        "zen_ig_discovery.txt");
                if (f.exists()) {
                    java.io.BufferedReader br =
                            new java.io.BufferedReader(
                                    new java.io.FileReader(f));
                    String l1 = br.readLine();
                    String l2 = br.readLine();
                    br.close();
                    if (l1 != null && l2 != null
                            && Long.parseLong(l1.trim()) == vc) {
                        names.add(l2.trim());
                    }
                }
            }
        } catch (Throwable ignored) {}
        for (String s : seeds) names.add(s);
        for (String name : names) {
            try {
                Class<?> c = Class.forName(name, false, loader);
                int intAccessors = 0;
                for (Method m : c.getMethods()) {
                    if (!Modifier.isStatic(m.getModifiers())
                            && m.getParameterTypes().length == 1
                            && m.getParameterTypes()[0] == int.class) {
                        intAccessors++;
                    }
                }
                if (intAccessors < 5) continue;
                mediaClass = c;
                diag("discovery fast path mediaClass=" + name
                        + " intAccessors=" + intAccessors
                        + " igVersionCode=" + vc);
                ThreadsDexScan.Result empty =
                        new ThreadsDexScan.Result();
                installCaptureLayers(empty);
                writeDiscoveryCache(name);
                // 1.6bug14: copy hook seed must install on the
                // fast path too; on seed miss fall through to
                // the full dex scan for copy candidates.
                if (installCopyHookSeed()) return true;
                diag("copy hook seed miss, falling back to dex scan");
                return false;
            } catch (Throwable ignored) {}
        }
        return false;
    }

    private static void writeDiscoveryCache(String mediaClassName) {
        try {
            Context ctx = appContext();
            if (ctx == null || mediaClassName == null) return;
            long vc = ctx.getPackageManager()
                    .getPackageInfo(IG_PKG, 0).versionCode;
            File f = new File(ctx.getFilesDir(),
                    "zen_ig_discovery.txt");
            FileOutputStream os = new FileOutputStream(f);
            os.write((vc + "\n" + mediaClassName + "\n")
                    .getBytes("UTF-8"));
            os.close();
        } catch (Throwable ignored) {}
    }

    private static void discover() throws Exception {
        if (tryFastDiscovery()) return;
        // 459: Media class obfuscated (generic Pando tree, as in
        // Threads 459). Scan first; never let the old class name
        // kill discovery. Media class comes from scan shapes.
        List<String> paths = new ArrayList<String>();
        Context ctx = appContext();
        if (ctx != null) {
            ApplicationInfo ai = ctx.getPackageManager().getApplicationInfo(IG_PKG, 0);
            if (ai.sourceDir != null) paths.add(ai.sourceDir);
            if (ai.splitSourceDirs != null) {
                for (String s : ai.splitSourceDirs) paths.add(s);
            }
        }
        ThreadsDexScan.Result r = ThreadsDexScan.scanApk(paths);
        diag("dex scan: " + r.dexFiles + " dex classes=" + r.classes
                + " videoVersions=" + r.mediaVideoVersionsMethod
                + " carousel=" + r.mediaCarouselMethod
                + " dash=" + r.mediaDashMethod
                + " mediaId=" + r.mediaIdMethod
                + " mediaClass=" + r.mediaClassName
                + " igCopy=" + r.igCopyCandidates.size()
                + (r.error != null ? " err=" + r.error : ""));
        try {
            mediaClass = Class.forName(MEDIA_CLASS, false, loader);
        } catch (Throwable t) {
            if (r.mediaClassName != null) {
                mediaClass = Class.forName(r.mediaClassName, false, loader);
                diag("media class generic tree: " + r.mediaClassName);
            } else {
                diag("media class not found old or scanned: " + t);
            }
        }
        if (mediaClass == null) {
            diag("copy hook not installed: no media class");
            if (CAPTURE_LAYERS_ENABLED) try { hookNetwork(); } catch (Throwable t) {
                diag("capture network layer failed: " + t);
            }
            return;
        }
        if (!copyHookInstalled && !installCopyHookSeed()) {
            installCopyHookFromScan(r);
        }
        if (r.mediaVideoVersionsMethod != null) {
            try {
                videoVersionsMethod = mediaClass.getDeclaredMethod(r.mediaVideoVersionsMethod);
                videoVersionsMethod.setAccessible(true);
            } catch (Throwable t) { diag("accessor videoVersionsMethod absent: " + t); }
        }
        if (r.mediaCarouselMethod != null) {
            try {
                carouselMethod = mediaClass.getDeclaredMethod(r.mediaCarouselMethod);
                carouselMethod.setAccessible(true);
            } catch (Throwable t) { diag("accessor carouselMethod absent: " + t); }
        }
        if (r.mediaDashMethod != null) {
            try {
                dashMethod = mediaClass.getDeclaredMethod(r.mediaDashMethod);
                dashMethod.setAccessible(true);
            } catch (Throwable t) { diag("accessor dashMethod absent: " + t); }
        }
        if (r.mediaIdMethod != null) {
            try {
                mediaIdMethod = mediaClass.getDeclaredMethod(r.mediaIdMethod);
                mediaIdMethod.setAccessible(true);
            } catch (Throwable t) { diag("accessor mediaIdMethod absent: " + t); }
        }
        installCaptureLayers(r);
        writeDiscoveryCache(mediaClass.getName());
        diag("adblock boundary disabled test36 promo-fix");
    }


    // ---- test5 multi-layer capture (auto-adapt, fail-open) ----
    private static synchronized void installCaptureLayers(ThreadsDexScan.Result r) {
        if (!CAPTURE_LAYERS_ENABLED) {
            if (!captureInstalled) {
                captureInstalled = true;
                diag("capture layers disabled (diag-only, no consumer)");
            }
            return;
        }
        if (captureInstalled) return;
        captureInstalled = true;
        try { hookAllMediaAccessors(); } catch (Throwable t) { diag("capture accessor layer failed: " + t); }
        try { hookGenericTreeAccess(); } catch (Throwable t) { diag("capture tree layer failed: " + t); }
        try { hookMediaConstructors(); } catch (Throwable t) { diag("capture ctor layer failed: " + t); }
        try { installSaveCandidates(r); } catch (Throwable t) { diag("capture save-repo layer failed: " + t); }
        try { hookNetwork(); } catch (Throwable t) { diag("capture network layer failed: " + t); }
        diag("capture layers installed " + layerCounts());
    }

    private static String layerCounts() {
        return "layers vv=" + vvCalls + " carousel=" + carouselCalls
                + " dash=" + dashCalls + " id=" + idCalls
                + " anyAccessor=" + anyAccessorCalls + " ctor=" + ctorCalls
                + " saveRepo=" + saveRepoCalls + " net=" + netCalls
                + " captures=" + captureCount;
    }

    private static void recordCaptureHistory(Object media, String layer,
            List<String> urls, String dash) {
        if (media == null || Boolean.TRUE.equals(suppressCapture.get())) return;
        boolean hasUrls = urls != null && !urls.isEmpty();
        if (!hasUrls && dash == null) return;
        CaptureEntry e = new CaptureEntry();
        e.media = media;
        e.urls = hasUrls ? new ArrayList<String>(urls)
                : new ArrayList<String>();
        e.dash = dash;
        e.id = mediaId(media);
        e.at = System.currentTimeMillis();
        e.layer = layer;
        if (!e.complete()) return;
        synchronized (captureHistory) {
            captureHistory.add(e);
            long cutoff = e.at - CAPTURE_MAX_AGE_MS;
            while (!captureHistory.isEmpty()
                    && (captureHistory.size() > 32
                        || captureHistory.get(0).at < cutoff)) {
                captureHistory.remove(0);
            }
        }
    }

    private static final ThreadLocal<Boolean> inFeedRecord =
            new ThreadLocal<Boolean>();
    // 1.6bug12: suppress capture recording while we probe
    // candidates for net-url matching (probing reads tree
    // fields, which would otherwise re-record candidates and
    // churn history order during binding).
    private static final ThreadLocal<Boolean> suppressCapture =
            new ThreadLocal<Boolean>();
    // test28: cheap home-feed capture. Feed bind/playback calls
    // id/carousel accessors even when dash/video_versions never
    // fire, so remember the media candidate itself (reference +
    // id + time only, no scanning/probing on the scroll path);
    // its source is probed once at freeze/click time.
    private static void recordFeedMediaCandidate(Object media,
            String layer, String knownId) {
        if (media == null || Boolean.TRUE.equals(suppressCapture.get())) return;
        try {
            String id = knownId;
            if (id == null && !Boolean.TRUE.equals(inFeedRecord.get())) {
                inFeedRecord.set(Boolean.TRUE);
                try { id = mediaId(media); }
                finally { inFeedRecord.remove(); }
            }
            if (id != null && id.length() > 24) id = id.substring(0, 24);
            long now = System.currentTimeMillis();
            synchronized (captureHistory) {
                if (!captureHistory.isEmpty()) {
                    CaptureEntry last =
                            captureHistory.get(captureHistory.size() - 1);
                    if (last.media == media) {
                        last.at = now;
                        last.layer = layer;
                        if (id != null && !"?".equals(id)) last.id = id;
                        return;
                    }
                }
                CaptureEntry e = new CaptureEntry();
                e.media = media;
                e.urls = new ArrayList<String>();
                e.id = id;
                e.at = now;
                e.layer = layer;
                captureHistory.add(e);
                long cutoff = now - CAPTURE_MAX_AGE_MS;
                while (!captureHistory.isEmpty()
                        && (captureHistory.size() > 32
                            || captureHistory.get(0).at < cutoff)) {
                    captureHistory.remove(0);
                }
            }
        } catch (Throwable ignored) {}
    }

    private static void recordMedia(Object media, String layer, List<String> urls) {
        try { recordMediaInner(media, layer, urls); }
        catch (Throwable ignored) {}
    }

    private static synchronized void recordMediaInner(Object media, String layer, List<String> urls) {
        if (media == null) return;
        recordFeedMediaCandidate(media, layer, null);
        lastMedia = media;
        lastCaptureAt = System.currentTimeMillis();
        if (urls != null && !urls.isEmpty()) {
            lastUrls = urls;
            lastUrlsMedia = media;
            captureCount++;
            String dash = lastDashMedia == media
                    && lastCaptureAt - lastDashAt <= CAPTURE_MAX_AGE_MS
                    ? lastDashManifest : null;
            recordCaptureHistory(media, layer, urls, dash);
            if (captureCount <= 5 || captureCount % 20 == 0) {
                diag("capture #" + captureCount + " layer=" + layer
                        + " urls=" + urls.size() + " id=" + mediaId(media));
            }
        }
    }


    // Hook every no-arg List/String accessor on Media (includes the
    // dex-discovered video_versions/carousel/dash/id accessors).
    // test4 evidence: video_versions alone never fired during Reel
    // playback, but bind/playback surely calls some Media accessor
    // (caption/id/image versions...), giving us the current instance;
    // urls are then probed on click via the discovered accessors.
    private static void hookAllMediaAccessors() {
        // test9 perf: hook ONLY the dex-discovered capture accessors
        // (video_versions/carousel/dash/id). test5-8 hooked ~235 Media
        // accessors, taxing every scroll/bind.
        java.util.Set<String> wanted = new java.util.HashSet<String>();
        if (videoVersionsMethod != null) wanted.add(videoVersionsMethod.getName());
        if (carouselMethod != null) wanted.add(carouselMethod.getName());
        if (dashMethod != null) wanted.add(dashMethod.getName());
        if (mediaIdMethod != null) wanted.add(mediaIdMethod.getName());
        int installed = 0;
        for (final Method m : mediaClass.getDeclaredMethods()) {
            if (!wanted.contains(m.getName())) continue;
            if (Modifier.isStatic(m.getModifiers()) || m.isSynthetic()) continue;
            if (m.getParameterTypes().length != 0) continue;
            Class<?> rt = m.getReturnType();
            if (rt != List.class && rt != String.class) continue;
            final String name = m.getName();
            try {
                XposedBridge.hookAllMethods(mediaClass, name, new XC_MethodHook() {
                    @Override protected void afterHookedMethod(MethodHookParam param) {
                        try {
                            anyAccessorCalls++;
                            Integer c = accessorCallCounts.get(name);
                            int n = c == null ? 1 : c.intValue() + 1;
                            accessorCallCounts.put(name, Integer.valueOf(n));
                            List<String> urls = null;
                            if (videoVersionsMethod != null && name.equals(videoVersionsMethod.getName())) {
                                vvCalls++;
                                urls = urlsFromVersions(param.getResult());
                            } else if (carouselMethod != null && name.equals(carouselMethod.getName())) {
                                carouselCalls++;
                            } else if (dashMethod != null && name.equals(dashMethod.getName())) {
                                dashCalls++;
                                Object d = param.getResult();
                                if (d instanceof String
                                        && ((String) d).contains("<MPD")) {
                                    lastDashManifest = (String) d;
                                    lastDashMedia = param.thisObject;
                                    lastDashAt = System.currentTimeMillis();
                                    recordCaptureHistory(param.thisObject,
                                            "dash-manifest",
                                            lastUrlsMedia == param.thisObject
                                                    ? lastUrls : null,
                                            (String) d);
                                    captureCount++;
                                    if (captureCount <= 5 || captureCount % 20 == 0) {
                                        diag("capture #" + captureCount
                                                + " layer=dash-manifest id="
                                                + mediaId(param.thisObject));
                                    }
                                }
                            } else if (mediaIdMethod != null && name.equals(mediaIdMethod.getName())) {
                                idCalls++;
                            }
                            if (n <= 2) {
                                Object res = param.getResult();
                                diag("accessor " + name + " call#" + n + " result="
                                        + (res == null ? "null" : res.getClass().getSimpleName()
                                           + (res instanceof List ? " size=" + ((List<?>) res).size() : "")));
                            }
                            if (mediaIdMethod != null
                                    && name.equals(mediaIdMethod.getName())) {
                                Object r = param.getResult();
                                recordFeedMediaCandidate(param.thisObject,
                                        "accessor:" + name,
                                        r instanceof String ? (String) r : null);
                                lastMedia = param.thisObject;
                                lastCaptureAt = System.currentTimeMillis();
                            } else {
                                recordMedia(param.thisObject,
                                        "accessor:" + name, urls);
                            }
                        } catch (Throwable ignored) {}
                    }
                });
                installed++;
            } catch (Throwable t) {
                diag("accessor hook failed " + name + ": " + t);
            }
        }
        diag("capture accessor hooks installed=" + installed);
    }

    // 459 generic Pando tree: fields read via (int hash) methods.
    // Hook those on Media, react only to our field hashes, so the
    // scroll path pays one int compare per tree read.
    private static void hookGenericTreeAccess() {
        if (videoVersionsMethod != null) return; // named accessors exist
        final int hVv = "video_versions".hashCode();
        final int hCar = "carousel_media".hashCode();
        final int hDash = "video_dash_manifest".hashCode();
        final int hId = "id".hashCode();
        int installed = 0;
        for (Method m : mediaClass.getMethods()) {
            // 1.6bug9: IG 459 tree accessors are ALL synthetic
            // (Ci0/CiC/BOA...), only BuA is not; excluding
            // synthetic hooked 1 method the app never calls,
            // so captures stayed 0 (diag 19:37). Hook every
            // (int) accessor regardless of return type.
            if (Modifier.isStatic(m.getModifiers())) continue;
            if (m.getParameterTypes().length != 1
                    || m.getParameterTypes()[0] != int.class) continue;
            try {
                XposedBridge.hookAllMethods(mediaClass, m.getName(), new XC_MethodHook() {
                    @Override protected void afterHookedMethod(MethodHookParam param) {
                        try {
                            if (param.args == null || param.args.length != 1
                                    || !(param.args[0] instanceof Integer)) return;
                            int h = ((Integer) param.args[0]).intValue();
                            if (h != hVv && h != hCar && h != hDash && h != hId) {
                                // 1.6bug8 direct save (Zen): feed bind
                                // reads caption/user/image fields long
                                // before playback, so ANY tree read
                                // marks this media as on-screen.
                                // Throttled to media changes; identity
                                // compare only on the scroll path.
                                if (!Boolean.TRUE.equals(inFeedRecord.get())
                                        && param.thisObject != lastBroadMedia) {
                                    lastBroadMedia = param.thisObject;
                                    recordFeedMediaCandidate(
                                            param.thisObject, "tree:any", null);
                                    lastMedia = param.thisObject;
                                    lastCaptureAt = System.currentTimeMillis();
                                }
                                return;
                            }
                            anyAccessorCalls++;
                            Object res = param.getResult();
                            if (h == hVv) {
                                vvCalls++;
                                List<String> urls = res instanceof List
                                        ? urlsFromVersions(res) : null;
                                recordMedia(param.thisObject, "tree:video_versions", urls);
                            } else if (h == hDash) {
                                dashCalls++;
                                if (res instanceof String
                                        && ((String) res).contains("<MPD")) {
                                    lastDashManifest = (String) res;
                                    lastDashMedia = param.thisObject;
                                    lastDashAt = System.currentTimeMillis();
                                    recordCaptureHistory(param.thisObject,
                                            "tree:dash",
                                            lastUrlsMedia == param.thisObject
                                                    ? lastUrls : null,
                                            (String) res);
                                    recordFeedMediaCandidate(param.thisObject,
                                            "tree:dash", null);
                                }
                            } else if (h == hId) {
                                idCalls++;
                                recordFeedMediaCandidate(param.thisObject,
                                        "tree:id",
                                        res instanceof String ? (String) res : null);
                                lastMedia = param.thisObject;
                                lastCaptureAt = System.currentTimeMillis();
                            } else {
                                carouselCalls++;
                                recordFeedMediaCandidate(param.thisObject,
                                        "tree:carousel", null);
                            }
                        } catch (Throwable ignored) {}
                    }
                });
                installed++;
            } catch (Throwable t) {
                diag("tree hook failed " + m.getName() + ": " + t);
            }
        }
        diag("capture tree hooks installed=" + installed);
    }

    private static void hookMediaConstructors() {
        java.util.Set<XC_MethodHook.Unhook> hooks = XposedBridge.hookAllConstructors(mediaClass,
                new XC_MethodHook() {
                    @Override protected void afterHookedMethod(MethodHookParam param) {
                        ctorCalls++;
                        lastCtorMedia = param.thisObject;
                        lastCtorAt = System.currentTimeMillis();
                        // 1.6bug9: ctor fired (20 in diag) but
                        // never recorded a candidate; fields may
                        // be empty at ctor time, id probed later
                        // at freeze via extractSource/mediaId.
                        recordFeedMediaCandidate(param.thisObject,
                                "ctor", null);
                        if (ctorCalls <= 3) diag("media ctor #" + ctorCalls);
                    }
                });
        diag("capture ctor hooks installed=" + (hooks == null ? 0 : hooks.size()));
    }

    // Threads-style save-repository/toggle shape (from dex scan):
    // observe-only, native save untouched. IG may have zero matches.
    private static void installSaveCandidates(ThreadsDexScan.Result r) {
        int installed = 0;
        List<ThreadsDexScan.MethodRef> all = new ArrayList<ThreadsDexScan.MethodRef>();
        all.addAll(r.saveToggleCandidates);
        all.addAll(r.saveOpCandidates);
        diag("save-repo candidates toggle=" + r.saveToggleCandidates.size()
                + " op=" + r.saveOpCandidates.size());
        for (ThreadsDexScan.MethodRef ref : all) {
            if (installed >= 6) break;
            try {
                Class<?> cls = Class.forName(ref.className, false, loader);
                Class<?>[] params = new Class<?>[ref.paramDescs.length];
                for (int i = 0; i < params.length; i++) params[i] = resolveDesc(ref.paramDescs[i]);
                Method m = cls.getDeclaredMethod(ref.methodName, params);
                XposedBridge.hookAllMethods(cls, ref.methodName, new XC_MethodHook() {
                    @Override protected void beforeHookedMethod(MethodHookParam param) {
                        try {
                            saveRepoCalls++;
                            for (Object a : param.args) {
                                if (a != null && mediaClass.isInstance(a)) {
                                    diag("save-repo capture id=" + mediaId(a));
                                    recordMedia(a, "save-repo", null);
                                }
                            }
                        } catch (Throwable ignored) {}
                    }
                });
                installed++;
            } catch (Throwable t) {
                diag("save-repo hook failed " + ref + ": " + t);
            }
        }
        diag("save-repo hooks installed=" + installed);
    }

    private static Class<?> resolveDesc(String d) throws Exception {
        if ("Z".equals(d)) return boolean.class;
        if ("B".equals(d)) return byte.class;
        if ("C".equals(d)) return char.class;
        if ("S".equals(d)) return short.class;
        if ("I".equals(d)) return int.class;
        if ("J".equals(d)) return long.class;
        if ("F".equals(d)) return float.class;
        if ("D".equals(d)) return double.class;
        if ("V".equals(d)) return void.class;
        if (d.startsWith("[")) {
            return java.lang.reflect.Array.newInstance(
                    resolveDesc(d.substring(1)), 0).getClass();
        }
        if (d.startsWith("L") && d.endsWith(";")) {
            return Class.forName(d.substring(1, d.length() - 1).replace('/', '.'), false, loader);
        }
        throw new IllegalArgumentException("desc " + d);
    }

    private static void recordNetUrl(String url, String layer) {
        if (url == null) return;
        // 1.6bug16: URL-ctor hook fires for every URL IG builds
        // (1000+ in diag, range requests + preloads); cheap
        // substring gate first, no toLowerCase allocation, and
        // dedupe the same URL inside 1s (net-match only needs
        // repeat hits over time, not every range request).
        if (!url.contains(".mp4")
                && !url.contains("cdninstagram")
                && !url.contains("fbcdn")) return;
        long nowMs = System.currentTimeMillis();
        if (url.equals(lastNetUrl) && nowMs - lastNetAt < 1000) return;
        netCalls++;
        lastNetUrl = url;
        lastNetAt = nowMs;
        synchronized (netUrlHistory) {
            netUrlHistory.add(new Object[]{url,
                    Long.valueOf(lastNetAt)});
            // Cap 1024, bulk-prune half when full (remove(0) in
            // a loop on an 8192 list was O(n) per call).
            if (netUrlHistory.size() > 1024) {
                netUrlHistory.subList(0, 512).clear();
            }
        }
        if (netCalls <= 3 || netCalls % 1000 == 0) {
            int q = url.indexOf('?');
            diag("net capture #" + netCalls + " layer=" + layer + " "
                    + (q > 0 ? url.substring(0, q) : url));
        }
    }

    private static void hookNetwork() {
        int installed = 0;
        try {
            XposedBridge.hookAllConstructors(URL.class, new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam param) {
                    try {
                        if (param.args.length == 1 && param.args[0] instanceof String) {
                            recordNetUrl((String) param.args[0], "URL");
                        }
                    } catch (Throwable ignored) {}
                }
            });
            installed++;
        } catch (Throwable t) { diag("net URL hook failed: " + t); }
        try {
            XposedHelpers.findAndHookMethod(android.media.MediaPlayer.class,
                    "setDataSource", String.class, new XC_MethodHook() {
                @Override protected void beforeHookedMethod(MethodHookParam param) {
                    try { recordNetUrl((String) param.args[0], "MediaPlayer"); } catch (Throwable ignored) {}
                }
            });
            installed++;
        } catch (Throwable t) { diag("net MediaPlayer hook failed: " + t); }
        try {
            XposedHelpers.findAndHookMethod(HttpURLConnection.class, "connect", new XC_MethodHook() {
                @Override protected void beforeHookedMethod(MethodHookParam param) {
                    try {
                        URL u = ((HttpURLConnection) param.thisObject).getURL();
                        if (u != null) recordNetUrl(u.toString(), "HttpURLConnection");
                    } catch (Throwable ignored) {}
                }
            });
            installed++;
        } catch (Throwable t) { diag("net HttpURLConnection hook failed: " + t); }
        // OkHttp if present under its public name (may be shaded).
        try {
            Class<?> builder = Class.forName("okhttp3.Request$Builder", false, loader);
            XposedHelpers.findAndHookMethod(builder, "url", String.class, new XC_MethodHook() {
                @Override protected void beforeHookedMethod(MethodHookParam param) {
                    try { recordNetUrl((String) param.args[0], "OkHttp"); } catch (Throwable ignored) {}
                }
            });
            installed++;
            diag("net OkHttp present");
        } catch (Throwable t) {
            diag("net OkHttp absent/shaded: " + t.getClass().getSimpleName());
        }
        diag("capture network hooks installed=" + installed);
    }

    // ---- test10 view-label ad-blocking (fail-open) ----
    // Cheap exact/contains check on short label text only; captions
    // (long text) never match. No boundary/classifier hooks, so the
    // scroll path carries nothing but this length-gated check.
    // 0=none 1=sponsored 2=CTA 3=cross-promo header
    private static int adLabelKind(CharSequence text) {
        if (text == null) return 0;
        int len = text.length();
        // 1.6bug31: prefix labels carry a username
        // ("Paid partnership with @x") and exceed 24 chars;
        // contains-checks below stay length-gated instead.
        if (len == 0 || len > 40) return 0;
        String t = text.toString().trim();
        if (t.isEmpty()) return 0;
        // 1.6bug27 audit vs IG 459 dex: zh ad labels/CTAs are
        // server-localized (no zh strings in dex/resources);
        // dex carries CTA enums SHOP_NOW/BOOK_NOW/SIGN_UP/
        // SEND_MESSAGE/CALL_NOW/GET_OFFER/APPLY_NOW/WATCH_MORE/
        // PLAY_GAME/GET_STARTED/CONTACT_US/ORDER_NOW/LISTEN_NOW/
        // VIEW_SHOP/WHATSAPP_MESSAGE/REQUEST_TIME/GET_QUOTE/
        // USE_APP/WATCH_VIDEO/OPEN_LINK/VISIT_PROFILE/BUY_NOW/
        // DONATE_NOW/SEE_MENU/GET_DIRECTIONS/TRY_NOW/
        // CLAIM_OFFER/REGISTER_NOW/PAID_PARTNERSHIP. Distinctive
        // exact CTAs only; generic 注册/预约/订阅/关注/下载/
        // Subscribe/Follow/Save/Message stay out (normal posts).
        if ((len <= 24 && (t.contains("赞助内容")
                        || t.contains("赞助")))
                // 1.6bug22 Reels bottom-right label ellipsized
                // to 赞… on screen (EFC ad, diag 21:05 no hit).
                || t.startsWith("赞…") || t.startsWith("赞...")
                // 1.6bug21 Reels ad label is exact 广告;
                // contains would false-positive short captions.
                || t.equals("广告") || t.equals("广告内容")
                || t.startsWith("广告内容 ·")
                || t.startsWith("广告 ·") || t.startsWith("广告·")
                || (len <= 24 && t.contains("付费合作"))
                || t.equals("Ad") || t.startsWith("Ad ·")
                || t.startsWith("Ad·")
                || t.regionMatches(true, 0, "Sponsored", 0, 9)
                || t.regionMatches(true, 0, "Paid partnership", 0, 16)
                || t.regionMatches(true, 0, "In paid partnership", 0, 19)
                // 1.7fix13: ad feedback card (Binance ad,
                // Zen 2026-12-24) -- the unit had no header
                // or IG CTA row at all, media row + this
                // card only; 立即交易 was burned into the
                // video creative, not a view. Exact card
                // texts only; collapse walks UP to the
                // media row (see collapseForLabelInner).
                || isAdFeedbackLabel(t))
            return 1;
        if (t.equals("获取应用") || t.equals("立即安装")
                || t.equals("安装应用") || t.equals("使用应用")
                || t.equals("立即下载") || t.equals("立即购买")
                || t.equals("了解详情")
                || t.equals("详细了解")
                || t.equals("了解更多")
                || t.equals("立即注册") || t.equals("立即预约")
                || t.equals("立即购物") || t.equals("现在购买")
                || t.equals("立即预订") || t.equals("致电我们")
                || t.equals("立即致电")
                || t.equals("发送WhatsApp消息")
                || t.equals("发送消息") || t.equals("拨打电话")
                || t.equals("立即拨打") || t.equals("查看店铺")
                || t.equals("获取优惠") || t.equals("领取优惠")
                || t.equals("立即申请") || t.equals("观看更多")
                || t.equals("立即观看") || t.equals("玩游戏")
                || t.equals("播放游戏") || t.equals("立即订购")
                || t.equals("立即下单") || t.equals("立即开始")
                || t.equals("立即开始吧") || t.equals("联系我们")
                || t.equals("获取报价") || t.equals("立即试用")
                // 1.7fix13: finance/game CTA bars missing
                // from the table (Binance 立即交易 class);
                // exact button text only, captions that
                // merely contain the words never match.
                || t.equals("立即交易") || t.equals("立即开户")
                || t.equals("立即体验") || t.equals("立即领取")
                || t.equals("查看菜单") || t.equals("获取路线")
                || t.equals("打开链接")
                || t.equals("发送 WhatsApp 消息")
                || t.equalsIgnoreCase("Install now")
                || t.equalsIgnoreCase("Get app")
                || t.equalsIgnoreCase("Shop now")
                || t.equalsIgnoreCase("Learn more")
                || t.equalsIgnoreCase("Sign up")
                || t.equalsIgnoreCase("Book now")
                || t.equalsIgnoreCase("Send message")
                || t.equalsIgnoreCase("Call now")
                || t.equalsIgnoreCase("Get offer")
                || t.equalsIgnoreCase("Apply now")
                || t.equalsIgnoreCase("Watch more")
                || t.equalsIgnoreCase("Play game")
                || t.equalsIgnoreCase("Get started")
                || t.equalsIgnoreCase("Contact us")
                || t.equalsIgnoreCase("Order now")
                || t.equalsIgnoreCase("Listen now")
                || t.equalsIgnoreCase("View shop")
                || t.equalsIgnoreCase("Send WhatsApp message")
                || t.equalsIgnoreCase("Request time")
                || t.equalsIgnoreCase("Get quote")
                || t.equalsIgnoreCase("Use app")
                || t.equalsIgnoreCase("Watch video")
                || t.equalsIgnoreCase("Open link")
                || t.equalsIgnoreCase("Visit profile")
                || t.equalsIgnoreCase("Buy now")
                || t.equalsIgnoreCase("Donate now")
                || t.equalsIgnoreCase("See menu")
                || t.equalsIgnoreCase("Get directions")
                || t.equalsIgnoreCase("Try now")
                || t.equalsIgnoreCase("Trade now")
                || t.equalsIgnoreCase("Claim now")
                || t.equalsIgnoreCase("Claim offer")
                || t.equalsIgnoreCase("Register now")) return 2;
        // 1.7fix9: suggested posts are NOT blocked any
        // more (Zen 2026-12-24 推荐别拦了, reversing fix7).
        // 为你推荐/为你精选/Suggested return 0 here; the
        // grid-ad evidence check reads those texts
        // directly instead of via kind 3.
        // 1.7fix3: Threads cross-promo subtitle, exact
        // shape only; collapse additionally requires an
        // exact "Threads" header in the same container, so
        // a normal caption with this wording is safe.
        if (isThreadsJoinedLabel(t)) return 3;
        // 1.7fix8: facebook cross-promo PYMK card header
        // subtitle exact 可能认识 (Zen 2026-12-24);
        // collapse additionally requires 打开应用 or
        // 查看主页 in the same container (see gate in
        // collapseForLabelInner), so a normal caption
        // with this wording is safe.
        if (t.equals("可能认识")
                || t.equalsIgnoreCase("People you may know"))
            return 3;
        return 0;
    }

    // 1.7fix13: exact ad-feedback card texts. This card
    // is generated by IG only under an ad, so it is
    // kind-1 proof; a normal caption cannot be exactly
    // this question/subtitle.
    private static boolean isAdFeedbackLabel(String t) {
        if (t == null) return false;
        return t.equals("你对这条广告有兴趣吗？")
                || t.equals("你对这条广告有兴趣吗?")
                || t.equals("你对这条广告有兴趣吗")
                || t.equals("帮助我们向你展示适当广告。")
                || t.equals("帮助我们向你展示适当广告")
                || t.equalsIgnoreCase(
                        "Are you interested in this ad?")
                || t.equalsIgnoreCase(
                        "Help us show you relevant ads.")
                || t.equalsIgnoreCase(
                        "Help us show you relevant ads");
    }

    private static boolean isThreadsJoinedLabel(String t) {
        if (t == null) return false;
        return t.matches("^.+和其他\\s*\\d+\\s*人已加入$")
                || t.matches("(?i)^.+ and \\d+ others? (have )?joined( Threads)?$");
    }

    private static boolean subtreeHasExactText(View root,
            String want) {
        try {
            java.util.ArrayDeque<View> stack =
                    new java.util.ArrayDeque<View>();
            stack.push(root);
            int budget = 300;
            while (!stack.isEmpty() && budget-- > 0) {
                View v = stack.pop();
                if (viewHasExactText(v, want)) return true;
                if (v instanceof ViewGroup) {
                    ViewGroup g = (ViewGroup) v;
                    for (int i = g.getChildCount() - 1; i >= 0; i--)
                        stack.push(g.getChildAt(i));
                }
            }
        } catch (Throwable ignored) {}
        return false;
    }

    // Header may sit in a sibling row of the same card:
    // climb from the label to (not past) the RecyclerView
    // child and search that subtree for exact "Threads".
    private static boolean threadsHeaderNear(View label,
            View container) {
        try {
            View scope = container;
            for (int i = 0; i < 8; i++) {
                if (subtreeHasExactText(scope, "Threads"))
                    return true;
                View parent = scope.getParent() instanceof View
                        ? (View) scope.getParent() : null;
                if (parent == null || parent.getClass().getName()
                        .contains("RecyclerView")) break;
                scope = parent;
            }
            return subtreeHasExactText(scope, "Threads");
        } catch (Throwable ignored) { return false; }
    }

    // 1.7fix8: PYMK companion gate, same climb as
    // threadsHeaderNear: 打开应用 sits in the header
    // row, 查看主页 on the user cards below.
    private static boolean pymkCompanionNear(View label,
            View container) {
        try {
            View scope = container;
            for (int i = 0; i < 8; i++) {
                if (subtreeHasExactText(scope, "打开应用")
                        || subtreeHasExactText(scope, "查看主页")
                        || subtreeHasExactText(scope, "Open app")
                        || subtreeHasExactText(scope, "View profile"))
                    return true;
                View parent = scope.getParent() instanceof View
                        ? (View) scope.getParent() : null;
                if (parent == null || parent.getClass().getName()
                        .contains("RecyclerView")) break;
                scope = parent;
            }
            return subtreeHasExactText(scope, "打开应用")
                    || subtreeHasExactText(scope, "查看主页");
        } catch (Throwable ignored) { return false; }
    }

    private static boolean isSponsoredLabel(CharSequence text) {
        return adLabelKind(text) != 0;
    }

    // Kind-1 sponsored, or a CTA that only appears on ads.
    private static boolean isStrongAdLabel(String t) {
        int kind = adLabelKind(t);
        if (kind == 1) return true;
        if (kind != 2) return false;
        // 1.6bug32: weak CTAs also sit on normal business /
        // profile posts (message/call/menu/shop/link), so a
        // weak CTA alone must never hide or skip content;
        // every entry point gates on this (collapseForLabel,
        // setText alpha-hide, preload watch, fullscreen skip).
        return !("发送消息".equals(t) || "了解更多".equals(t)
                || "联系我们".equals(t) || "查看菜单".equals(t)
                || "查看店铺".equals(t) || "使用应用".equals(t)
                || "拨打电话".equals(t) || "打开链接".equals(t)
                || "Send message".equalsIgnoreCase(t)
                || "Learn more".equalsIgnoreCase(t)
                || "Contact us".equalsIgnoreCase(t)
                || "See menu".equalsIgnoreCase(t)
                || "View shop".equalsIgnoreCase(t)
                || "Use app".equalsIgnoreCase(t)
                || "Call now".equalsIgnoreCase(t)
                || "Open link".equalsIgnoreCase(t)
                || "Visit profile".equalsIgnoreCase(t));
    }

    // 1.6bug24: Litho/custom label views may expose getText()
    // without being a TextView. Cached reflection, shared by
    // anyViewLabel (discovery) and adLabelString (re-check in
    // collapseForLabel); before this, a label found only via
    // reflection was rejected by collapseForLabel as "rebound".
    // getTextMethods is declared further down; static fields are
    // initialized before any method runs, so order is harmless.
    private static final Object NO_GET_TEXT = new Object();

    private static String reflectedGetTextLabel(View v) {
        try {
            Class<?> c = v.getClass();
            Object cached = getTextMethods.get(c);
            java.lang.reflect.Method m;
            if (cached != null) {
                m = cached == NO_GET_TEXT ? null
                        : (java.lang.reflect.Method) cached;
            } else {
                try { m = c.getMethod("getText"); }
                catch (Throwable t) { m = null; }
                if (m != null && !CharSequence.class.isAssignableFrom(m.getReturnType())) m = null;
                getTextMethods.putIfAbsent(c,
                        m == null ? NO_GET_TEXT : (Object) m);
            }
            if (m != null) {
                Object t = m.invoke(v);
                if (t instanceof CharSequence && adLabelKind((CharSequence) t) != 0)
                    return t.toString().trim();
            }
        } catch (Throwable ignored) {}
        return null;
    }

    // Current ad-label string of a view: TextView text first, then
    // contentDescription (any view), then reflective getText().
    // Returns null if none matches.
    private static String adLabelString(View v) {
        try {
            if (v instanceof TextView) {
                CharSequence t = ((TextView) v).getText();
                if (adLabelKind(t) != 0) return t.toString().trim();
            }
            CharSequence cd = v.getContentDescription();
            if (adLabelKind(cd) != 0) return cd.toString().trim();
        } catch (Throwable ignored) {}
        return reflectedGetTextLabel(v);
    }

    // test28 anti-flash: a collapsed sponsored row is restored
    // only on positive evidence it now shows a normal post
    // header (non-empty, non-ad short label). Empty/cleared text
    // during Litho rebind/scroll must not restore then re-collapse.
    private static boolean isNormalHeaderLabel(View v) {
        try {
            CharSequence[] cs = new CharSequence[2];
            if (v instanceof TextView) cs[0] = ((TextView) v).getText();
            cs[1] = v.getContentDescription();
            for (CharSequence c : cs) {
                if (c == null) continue;
                String t = c.toString().trim();
                if (!t.isEmpty() && t.length() <= 30
                        && adLabelKind(t) == 0) return true;
            }
        } catch (Throwable ignored) {}
        return false;
    }

    private static boolean subtreeHasNormalHeader(View root) {
        try {
            java.util.ArrayDeque<View> stack =
                    new java.util.ArrayDeque<View>();
            stack.push(root);
            int budget = 200;
            while (!stack.isEmpty() && budget-- > 0) {
                View v = stack.pop();
                if (isNormalHeaderLabel(v)) return true;
                if (v instanceof ViewGroup) {
                    ViewGroup g = (ViewGroup) v;
                    for (int i = g.getChildCount() - 1; i >= 0; i--) {
                        stack.push(g.getChildAt(i));
                    }
                }
            }
        } catch (Throwable ignored) {}
        return false;
    }

    private static synchronized void installViewLabelAdBlock() {
        if (viewLabelHookInstalled) return;
        viewLabelHookInstalled = true;
        int installed = 0;
        XC_MethodHook hook = new XC_MethodHook() {
            @Override protected void afterHookedMethod(MethodHookParam param) {
                try {
                    if (!(param.thisObject instanceof TextView)) return;
                    if (param.args == null || param.args.length == 0) return;
                    Object a = param.args[0];
                    CharSequence text = a instanceof CharSequence
                            ? (CharSequence) a : null;
                    onLabelText((TextView) param.thisObject, text);
                } catch (Throwable ignored) {}
            }
        };
        try {
            XposedHelpers.findAndHookMethod(TextView.class, "setText",
                    CharSequence.class, hook);
            installed++;
        } catch (Throwable t) {
            diag("adblock view-label setText hook failed: " + t);
        }
        try {
            XposedHelpers.findAndHookMethod(TextView.class, "setText",
                    CharSequence.class, TextView.BufferType.class, hook);
            installed++;
        } catch (Throwable t) {
            diag("adblock view-label setText(BufferType) hook failed: " + t);
        }
        diag("adblock view-label hooks installed=" + installed
                + " early=true");
    }


    // test20: hide sponsored posts at bind time, before draw, so
    // they never flash on screen while scrolling. RecyclerView.
    // Adapter.bindViewHolder is final in AndroidX, so hooking the
    // base class intercepts every feed adapter. After bind, scan
    // the holder itemView subtree (capped) for a sponsored label;
    // collapse the header row immediately and expand to sibling
    // body rows on pre-draw once attached/laid out.
    private static synchronized void installBindAdBlock() {
        // 1.7fix25: restore-only bind hook (no prehide collapse)
        if (bindHookInstalled) return;
        bindHookInstalled = true;
        String[] candidates = {
            "androidx.recyclerview.widget.RecyclerView$Adapter",
            "android.support.v7.widget.RecyclerView$Adapter",
        };
        for (String name : candidates) {
            try {
                Class<?> adapter = Class.forName(name, false, loader);
                Class<?> vh = Class.forName(
                        name.replace("$Adapter", "$ViewHolder"),
                        false, loader);
                XposedHelpers.findAndHookMethod(adapter, "bindViewHolder",
                        vh, int.class, new XC_MethodHook() {
                    @Override protected void afterHookedMethod(
                            MethodHookParam param) {
                        try {
                            Object holder = param.args[0];
                            int position = (Integer) param.args[1];
                            java.lang.reflect.Field f =
                                    holder.getClass().getField("itemView");
                            Object iv = f.get(holder);
                            if (iv instanceof View) {
                                probeRvBindCalls.incrementAndGet();
                                feedProbe(param.thisObject, (View) iv, position);
                                onBindItemView(param.thisObject, (View) iv, position);
                            }
                        } catch (Throwable ignored) {}
                    }
                });
                diag("adblock bind hook installed adapter=" + name);
                return;
            } catch (Throwable t) {
                diag("adblock bind hook failed " + name + ": " + t);
            }
        }
    }

    // 1.4.3: discover adapter via MainFeedRecyclerView.getAdapter()
    // during sweep, hook onBindViewHolder/bindViewHolder in its
    // hierarchy (most-derived onBindViewHolder preferred).
    private static final java.util.WeakHashMap<ViewGroup, String>
            bindDiscoveryDone =
            new java.util.WeakHashMap<ViewGroup, String>();

    private static void discoverBindHook(ViewGroup rv) {
        try {
            // 1.7fix45: reflective getAdapter walk every
            // 300ms sweep per RV; once this RV's adapter
            // class is hooked, never rediscover for it.
            synchronized (bindDiscoveryDone) {
                if (bindDiscoveryDone.containsKey(rv)) return;
            }
            Object adapter = null;
            for (Class<?> c = rv.getClass(); c != null; c = c.getSuperclass()) {
                try {
                    Method m = c.getDeclaredMethod("getAdapter");
                    m.setAccessible(true);
                    adapter = m.invoke(rv);
                    break;
                } catch (NoSuchMethodException e) { /* walk up */ }
            }
            if (adapter == null) return;
            String adapterName = adapter.getClass().getName();
            if (bindHookedClasses.contains(adapterName)) {
                synchronized (bindDiscoveryDone) {
                    bindDiscoveryDone.put(rv, adapterName);
                }
                return;
            }
            Method onBind = null, bind = null, getView = null;
            for (Class<?> c = adapter.getClass(); c != null; c = c.getSuperclass()) {
                for (Method m : c.getDeclaredMethods()) {
                    // 1.7fix38: IG459 feed adapter X.02xg is a
                    // ListAdapter (dex: 02xg->0109->0107->08i0),
                    // not RecyclerView.Adapter. Real bind is
                    // X.08i0.getView(int,View,ViewGroup):View.
                    if ("getView".equals(m.getName()) && getView == null
                            && m.getParameterTypes().length == 3
                            && m.getParameterTypes()[0] == int.class
                            && View.class.isAssignableFrom(
                                    m.getParameterTypes()[1])
                            && ViewGroup.class.isAssignableFrom(
                                    m.getParameterTypes()[2])
                            && View.class.isAssignableFrom(
                                    m.getReturnType())) {
                        getView = m;
                        continue;
                    }
                    if (m.getParameterTypes().length != 2) continue;
                    if (m.getParameterTypes()[1] != int.class) continue;
                    if (Modifier.isStatic(m.getModifiers())) continue;
                    if ("onBindViewHolder".equals(m.getName()) && onBind == null
                            && !c.getName().endsWith("RecyclerView$Adapter")) {
                        onBind = m;
                    } else if ("bindViewHolder".equals(m.getName()) && bind == null) {
                        bind = m;
                    }
                }
            }
            final Method target = onBind != null ? onBind
                    : (bind != null ? bind : getView);
            if (target == null) {
                bindHookedClasses.add(adapterName);
                synchronized (bindDiscoveryDone) {
                    bindDiscoveryDone.put(rv, adapterName);
                }
                diag("adblock bind hook no method adapter=" + adapterName);
                return;
            }
            target.setAccessible(true);
            XposedBridge.hookAllMethods(target.getDeclaringClass(), target.getName(), new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam param) {
                    try {
                        // 1.7fix38 getView path: result is
                        // the bound row, arg0 is position.
                        if (param.args.length == 3
                                && param.args[0] instanceof Integer
                                && param.getResult() instanceof View) {
                            probeGetViewCalls.incrementAndGet();
                            feedProbe(param.thisObject,
                                    (View) param.getResult(),
                                    (Integer) param.args[0]);
                            onBindItemView(param.thisObject,
                                    (View) param.getResult(),
                                    (Integer) param.args[0]);
                            return;
                        }
                        if (param.args.length != 2
                                || !(param.args[1] instanceof Integer)) return;
                        Object holder = param.args[0];
                        int position = (Integer) param.args[1];
                        Object iv = null;
                        for (Class<?> c = holder.getClass(); c != null && iv == null;
                                c = c.getSuperclass()) {
                            try {
                                java.lang.reflect.Field f =
                                        c.getDeclaredField("itemView");
                                f.setAccessible(true);
                                iv = f.get(holder);
                            } catch (NoSuchFieldException e) { /* walk up */ }
                        }
                        if (iv instanceof View) {
                            feedProbe(param.thisObject, (View) iv,
                                    position);
                            onBindItemView(param.thisObject, (View) iv, position);
                        }
                    } catch (Throwable ignored) {}
                }
            });
            bindHookedClasses.add(adapterName);
            synchronized (bindDiscoveryDone) {
                bindDiscoveryDone.put(rv, adapterName);
            }
            diag("adblock bind hook installed class=" + adapterName
                    + " method=" + target.getName()
                    + " declared=" + target.getDeclaringClass().getName());
        } catch (Throwable t) {
            diag("adblock bind discovery failed: " + t);
        }
    }

    // 1.7fix38 feed-unit probe: pando-probe proved feed ads
    // do not carry proof fields on Pando list elements
    // (30 elems, kind=0, hits=0). Next entry: adapter
    // getView position -> getItem(position) model, correlated
    // with the row's own sponsored label as ground truth.
    // Probe only: log item class, proof kind/fields, and
    // ad/feed-named fields; never delete or collapse here.
    // 1.7fix45 PRODUCTION: key grouping proven on device
    // (fix38 diag keyCollapsed=14, ads gone). Probe and
    // heartbeat logging OFF: feed-probe 44 + heartbeat 23
    // + pando-probe 30 diag broadcasts in one short diag,
    // each a main-thread label/component scan. Flip to
    // true only for a future diagnostic build.
    private static final boolean PROBE_MODE = false;
    private static final java.util.concurrent.atomic.AtomicInteger
            feedProbeLogged =
            new java.util.concurrent.atomic.AtomicInteger();
    private static final java.util.concurrent.atomic.AtomicInteger
            feedProbeBinds =
            new java.util.concurrent.atomic.AtomicInteger();
    // 1.7fix38 trigger counters. fix30 diag: getView hook
    // installed, feed-probe zero rows. Dex: X.08i0.getView
    // is PUBLIC FINAL, no override, so feed rows are never
    // bound through getView (RV/Litho binds internally;
    // X.02xg is only a ListAdapter wrapper). Probe also
    // runs from sweep; heartbeat proves which path fires.
    private static final java.util.concurrent.atomic.AtomicInteger
            probeGetViewCalls =
            new java.util.concurrent.atomic.AtomicInteger();
    private static final java.util.concurrent.atomic.AtomicInteger
            probeRvBindCalls =
            new java.util.concurrent.atomic.AtomicInteger();
    private static final java.util.concurrent.atomic.AtomicInteger
            probeSweepRows =
            new java.util.concurrent.atomic.AtomicInteger();
    private static volatile long probeHeartbeatAt;
    private static volatile boolean feedProbeErrorLogged;

    private static void probeHeartbeat() {
        if (!PROBE_MODE) return;
        long now = System.currentTimeMillis();
        if (now - probeHeartbeatAt < 5000) return;
        probeHeartbeatAt = now;
        diag("adblock probe-heartbeat ver=1.7fix45 getView="
                + probeGetViewCalls.get()
                + " rvBind=" + probeRvBindCalls.get()
                + " sweepRows=" + probeSweepRows.get()
                + " feedProbeBinds=" + feedProbeBinds.get()
                + " feedProbeLogged=" + feedProbeLogged.get()
                + " labeledLogged=" + feedProbeLabeledLogged.get()
                + " unlabeledLogged="
                + feedProbeUnlabeledLogged.get()
                + " keyIds=" + provenAdMediaIds.size()
                + " keyCollapsed=" + keyCollapsedTotal.get()
                + " keyRestored=" + keyRestoredTotal.get());
    }

    private static final java.util.Set<String> feedProbeAdaptersSeen =
            java.util.Collections.synchronizedSet(
                    new java.util.HashSet<String>());
    // 1.7fix38: probe every surface Zen scrolls (home feed,
    // post detail, Reels, profile...), caps per surface so
    // one surface cannot starve the others.
    private static final java.util.Map<String,
            java.util.concurrent.atomic.AtomicInteger>
            feedProbeBindsBySurface =
            new java.util.concurrent.ConcurrentHashMap<String,
                    java.util.concurrent.atomic.AtomicInteger>();
    private static final java.util.Map<String,
            java.util.concurrent.atomic.AtomicInteger>
            feedProbeLoggedBySurface =
            new java.util.concurrent.ConcurrentHashMap<String,
                    java.util.concurrent.atomic.AtomicInteger>();
    // 1.7fix38: labeled (sponsored) rows get their own
    // generous cap per surface so unlabeled sampling can
    // never starve them (fix32 diag: logged=80 cap full,
    // comp probe got zero new rows). Unlabeled = sample.
    private static final java.util.Map<String,
            java.util.concurrent.atomic.AtomicInteger>
            feedProbeLabeledBySurface =
            new java.util.concurrent.ConcurrentHashMap<String,
                    java.util.concurrent.atomic.AtomicInteger>();
    private static final java.util.Map<String,
            java.util.concurrent.atomic.AtomicInteger>
            feedProbeUnlabeledBySurface =
            new java.util.concurrent.ConcurrentHashMap<String,
                    java.util.concurrent.atomic.AtomicInteger>();
    private static final java.util.concurrent.atomic.AtomicInteger
            feedProbeLabeledLogged =
            new java.util.concurrent.atomic.AtomicInteger();
    private static final java.util.concurrent.atomic.AtomicInteger
            feedProbeUnlabeledLogged =
            new java.util.concurrent.atomic.AtomicInteger();
    // Dedup: sweep re-probes the same visible rows every
    // round; identical surface+label+height+comp rows log
    // once. Bounded set, cleared when full.
    private static final java.util.Set<String> feedProbeSeen =
            java.util.Collections.synchronizedSet(
                    new java.util.HashSet<String>());

    private static java.util.concurrent.atomic.AtomicInteger
            probeCounter(java.util.Map<String,
                    java.util.concurrent.atomic.AtomicInteger> m,
                    String key) {
        java.util.concurrent.atomic.AtomicInteger c = m.get(key);
        if (c == null) {
            c = new java.util.concurrent.atomic.AtomicInteger();
            java.util.concurrent.atomic.AtomicInteger prev =
                    m.putIfAbsent(key, c);
            if (prev != null) c = prev;
        }
        return c;
    }

    // Surface from ancestor RV class/id + activity class.
    // Returns {surface, rvClass, rvId, activityClass}.
    private static String[] probeSurface(View itemView) {
        String rvClass = "none", rvId = "none";
        StringBuilder chain = new StringBuilder();
        View v = itemView;
        int depth = 0;
        while (v != null && depth++ < 40) {
            String cn = v.getClass().getName();
            chain.append(' ').append(cn.toLowerCase());
            if ("none".equals(rvClass)
                    && cn.contains("RecyclerView")) {
                rvClass = cn;
                try {
                    if (v.getId() != View.NO_ID)
                        rvId = v.getResources()
                                .getResourceEntryName(v.getId());
                } catch (Throwable ignored) {}
            }
            android.view.ViewParent par = v.getParent();
            v = par instanceof View ? (View) par : null;
        }
        String act = "none";
        try {
            android.content.Context ctx = itemView.getContext();
            while (ctx instanceof android.content.ContextWrapper
                    && !(ctx instanceof android.app.Activity))
                ctx = ((android.content.ContextWrapper) ctx)
                        .getBaseContext();
            if (ctx != null) act = ctx.getClass().getName();
        } catch (Throwable ignored) {}
        String hay = (chain + " " + rvId + " " + act).toLowerCase();
        String surface;
        if (hay.contains("mainfeed")) surface = "feed";
        else if (hay.contains("clips") || hay.contains("reel"))
            surface = "reels";
        else if (hay.contains("profile")) surface = "profile";
        else if (hay.contains("comment")) surface = "comments";
        else if (hay.contains("explore") || hay.contains("search"))
            surface = "explore";
        else if (hay.contains("direct")) surface = "direct";
        else if (hay.contains("media") || hay.contains("detail"))
            surface = "reels"; // 1.7fix38 post tap = Reels
        else surface = "other";
        return new String[]{surface, rvClass, rvId, act};
    }

    private static String feedRowLabel(View itemView) {
        java.util.ArrayDeque<View> stack =
                new java.util.ArrayDeque<View>();
        stack.push(itemView);
        int budget = 200;
        while (!stack.isEmpty() && budget-- > 0) {
            View v = stack.pop();
            String label = sponsoredSweepLabel(v);
            if (label != null && !(adLabelKind(label) == 2
                    && !isStrongAdLabel(label)))
                return label;
            if (v instanceof ViewGroup) {
                ViewGroup g = (ViewGroup) v;
                for (int i = g.getChildCount() - 1; i >= 0; i--)
                    stack.push(g.getChildAt(i));
            }
        }
        return null;
    }

    // 1.7fix38 component probe: fix31 diag sweepRows=823
    // logged=80 but ad rows pos=-1 item=null (Litho binder:
    // getChildAdapterPosition=-1, getItem(-1)=null), adapter
    // lists A02:List[4]X.04zJ etc. do not map to rows.
    // IG459 dex: LithoView A00/A01=ComponentTree,
    // A02=X.0Vcl component. Walk row LithoViews, dump
    // component/tree object classes + their object fields
    // with ad-proof kind, vs sponsored label ground truth.
    private static String probeObjFields(Object o, int depth) {
        StringBuilder sb = new StringBuilder();
        if (o == null) return "null";
        sb.append(o.getClass().getName());
        int k = adElementKind(o, 0);
        if (k != 0) sb.append("/kind").append(k)
                .append('[').append(adFieldsSetOf(o)).append(']');
        if (depth <= 0) return sb.toString();
        sb.append('{');
        int n = 0;
        for (Class<?> c = o.getClass(); c != null
                && !c.getName().startsWith("java.")
                && !c.getName().startsWith("android.");
                c = c.getSuperclass()) {
            for (java.lang.reflect.Field f : c.getDeclaredFields()) {
                if (java.lang.reflect.Modifier.isStatic(
                        f.getModifiers())) continue;
                if (f.getType().isPrimitive()) continue;
                try {
                    f.setAccessible(true);
                    Object v = f.get(o);
                    if (v == null) continue;
                    if (n++ > 0) sb.append(' ');
                    sb.append(f.getName()).append('=');
                    if (v instanceof String || v instanceof Number
                            || v instanceof Boolean) {
                        String s = String.valueOf(v);
                        sb.append(s.length() > 40
                                ? s.substring(0, 40) : s);
                    } else if (v instanceof java.util.Collection) {
                        java.util.Collection<?> col =
                                (java.util.Collection<?>) v;
                        sb.append("List[").append(col.size())
                                .append(']');
                        for (Object e : col) {
                            if (e != null) {
                                sb.append(probeObjFields(e, 0));
                                break;
                            }
                        }
                    } else {
                        sb.append(probeObjFields(v, depth - 1));
                    }
                } catch (Throwable ignored) {}
                if (n >= 14 || sb.length() > 900) break;
            }
            if (n >= 14 || sb.length() > 900) break;
        }
        sb.append('}');
        return sb.toString();
    }

    private static String probeComponents(View itemView) {
        StringBuilder sb = new StringBuilder();
        java.util.ArrayDeque<View> stack =
                new java.util.ArrayDeque<View>();
        stack.push(itemView);
        int budget = 200, litho = 0;
        while (!stack.isEmpty() && budget-- > 0 && litho < 4) {
            View v = stack.pop();
            if ("com.facebook.litho.LithoView".equals(
                    v.getClass().getName())) {
                litho++;
                for (String fn : new String[]{"A02", "A00", "A01"}) {
                    try {
                        java.lang.reflect.Field f =
                                v.getClass().getField(fn);
                        Object o = f.get(v);
                        if (o == null) continue;
                        if (sb.length() > 0) sb.append(" | ");
                        sb.append(fn).append('=')
                                .append(probeObjFields(o,
                                        "A02".equals(fn) ? 2 : 1));
                    } catch (Throwable ignored) {}
                    if (sb.length() > 1400) break;
                }
                if (sb.length() > 1400) break;
            }
            if (v instanceof ViewGroup) {
                ViewGroup g = (ViewGroup) v;
                for (int i = g.getChildCount() - 1; i >= 0; i--)
                    stack.push(g.getChildAt(i));
            }
        }
        if (litho == 0) sb.append("noLitho row=")
                .append(itemView.getClass().getName());
        return sb.toString();
    }

    private static void feedProbe(Object adapter, View itemView,
            int position) {
        if (!PROBE_MODE) return;
        try {
            String[] surf = probeSurface(itemView);
            String surface = surf[0];
            int binds = probeCounter(feedProbeBindsBySurface,
                    surface).incrementAndGet();
            feedProbeBinds.incrementAndGet();
            String label = feedRowLabel(itemView);
            // Adapter inventory once per class: list fields
            // (feed_items candidates) with size + elem class.
            String adapterName = adapter.getClass().getName();
            if (feedProbeAdaptersSeen.size() < 24
                    && feedProbeAdaptersSeen.add(
                            adapterName + "@" + surface)) {
                StringBuilder inv = new StringBuilder();
                for (Class<?> c = adapter.getClass(); c != null
                        && !c.getName().startsWith("java.");
                        c = c.getSuperclass()) {
                    for (java.lang.reflect.Field f
                            : c.getDeclaredFields()) {
                        if (java.lang.reflect.Modifier.isStatic(
                                f.getModifiers())) continue;
                        String fn = f.getName().toLowerCase();
                        boolean listLike = java.util.Collection.class
                                .isAssignableFrom(f.getType());
                        if (!listLike && !fn.contains("ad")
                                && !fn.contains("feed")
                                && !fn.contains("inject")
                                && !fn.contains("sponsor")) continue;
                        try {
                            f.setAccessible(true);
                            Object v = f.get(adapter);
                            if (inv.length() > 0) inv.append(' ');
                            inv.append(f.getName()).append(':')
                                    .append(f.getType()
                                            .getSimpleName());
                            if (v instanceof java.util.Collection) {
                                java.util.Collection<?> col =
                                        (java.util.Collection<?>) v;
                                inv.append('[').append(col.size())
                                        .append(']');
                                for (Object o : col) {
                                    if (o != null) {
                                        inv.append(probeObjFields(
                                                o, 1));
                                        break;
                                    }
                                }
                            } else {
                                inv.append(v == null ? "=null"
                                        : "=" + v.getClass()
                                                .getName());
                            }
                        } catch (Throwable ignored) {}
                        if (inv.length() > 600) break;
                    }
                    if (inv.length() > 600) break;
                }
                diag("adblock feed-probe ver=1.7fix45 surface="
                        + surface + " adapter=" + adapterName
                        + " rv=" + surf[1] + " rvId=" + surf[2]
                        + " act=" + surf[3]
                        + " fields=[" + inv + "]");
            }
            if (label == null && binds > 300) return;
            Object item = null;
            try {
                java.lang.reflect.Method gi = adapter.getClass()
                        .getMethod("getItem", int.class);
                item = gi.invoke(adapter,
                        Integer.valueOf(position));
            } catch (Throwable ignored) {}
            int kind = item == null ? 0 : adElementKind(item, 0);
            String set = kind != 0 ? adFieldsSetOf(item) : "";
            // Item fields with ad/feed/inject/sponsor names,
            // plus nested object proof one level down.
            StringBuilder named = new StringBuilder();
            if (item != null) {
                for (Class<?> c = item.getClass(); c != null
                        && !c.getName().startsWith("java.");
                        c = c.getSuperclass()) {
                    for (java.lang.reflect.Field f
                            : c.getDeclaredFields()) {
                        if (java.lang.reflect.Modifier.isStatic(
                                f.getModifiers())) continue;
                        String fn = f.getName().toLowerCase();
                        if (!fn.contains("ad") && !fn.contains("feed")
                                && !fn.contains("inject")
                                && !fn.contains("sponsor")
                                && !fn.contains("media")
                                && !fn.contains("item")) continue;
                        try {
                            f.setAccessible(true);
                            Object v = f.get(item);
                            if (named.length() > 0) named.append(' ');
                            named.append(f.getName()).append(':')
                                    .append(f.getType()
                                            .getSimpleName());
                            if (v == null) {
                                named.append("=null");
                            } else if (v instanceof Boolean
                                    || v instanceof Number
                                    || v instanceof String) {
                                named.append('=').append(v);
                            } else {
                                named.append('=').append(
                                        v.getClass().getName());
                                int nk = adElementKind(v, 0);
                                if (nk != 0)
                                    named.append("/kind").append(nk)
                                            .append('[')
                                            .append(adFieldsSetOf(v))
                                            .append(']');
                            }
                        } catch (Throwable ignored) {}
                        if (named.length() > 600) break;
                    }
                    if (named.length() > 600) break;
                }
            }
            // 1.7fix38 split caps + dedup. Labeled rows
            // (sponsored ground truth) always log up to
            // 200/surface; unlabeled rows are a 20/surface
            // comparison sample. Comp computed before the
            // slot is reserved so duplicates waste nothing.
            boolean labeled = label != null || kind != 0;
            if (!labeled && probeCounter(
                    feedProbeUnlabeledBySurface, surface)
                    .get() >= 20) return;
            String comp = probeComponents(itemView);
            String sig = surface + "|" + label + "|"
                    + itemView.getHeight() + "|" + kind + "|"
                    + comp.hashCode();
            synchronized (feedProbeSeen) {
                if (feedProbeSeen.size() > 2000)
                    feedProbeSeen.clear();
                if (!feedProbeSeen.add(sig)) return;
            }
            java.util.concurrent.atomic.AtomicInteger loggedC =
                    probeCounter(labeled
                            ? feedProbeLabeledBySurface
                            : feedProbeUnlabeledBySurface, surface);
            int cap = labeled ? 200 : 20;
            if (loggedC.incrementAndGet() > cap) return;
            feedProbeLogged.incrementAndGet();
            (labeled ? feedProbeLabeledLogged
                    : feedProbeUnlabeledLogged).incrementAndGet();
            diag("adblock feed-probe ver=1.7fix45 surface="
                    + surface + " rv=" + surf[1]
                    + " rvId=" + surf[2] + " act=" + surf[3]
                    + " pos="
                    + position + " label=" + label
                    + " item=" + (item == null ? "null"
                            : item.getClass().getName())
                    + " kind=" + kind + " fields=[" + set
                    + "] named=[" + named + "] binds=" + binds
                    + " h=" + itemView.getHeight()
                    + " comp=[" + comp + "]");
        } catch (Throwable t) {
            if (!feedProbeErrorLogged) {
                feedProbeErrorLogged = true;
                diag("adblock feed-probe error ver=1.7fix45: " + t);
            }
        }
    }

    // 1.7fix38 sweep-driven probe over visible RV children;
    // adapter via getAdapter(), pos via childAdapterPos.
    private static volatile long sweepProbeLastMs;
    private static void sweepFeedProbe(ViewGroup rv) {
        if (!PROBE_MODE) return;
        try {
            // 1.7fix38 perf: probe label-scans every row;
            // 1s cadence is enough for diag, sweep cadence
            // was stealing main-thread time (Zen: still
            // not smooth). Blocking path unaffected.
            long nowP = android.os.SystemClock.uptimeMillis();
            if (nowP - sweepProbeLastMs < 1000) return;
            sweepProbeLastMs = nowP;
            probeHeartbeat();
            Object adapter = null;
            for (Class<?> c = rv.getClass(); c != null; c = c.getSuperclass()) {
                try {
                    Method m = c.getDeclaredMethod("getAdapter");
                    m.setAccessible(true);
                    adapter = m.invoke(rv);
                    break;
                } catch (NoSuchMethodException e) { }
            }
            if (adapter == null) return;
            for (int i = 0; i < rv.getChildCount(); i++) {
                View child = rv.getChildAt(i);
                if (child == null) continue;
                probeSweepRows.incrementAndGet();
                feedProbe(adapter, child, childAdapterPos(rv, child));
            }
        } catch (Throwable ignored) {}
    }

    // 1.7fix38 LITHO key grouping (data-layer breakthrough).
    // fix33 diag proof: ad unit rows share one media id in
    // ComponentTree.A0G keys -- header
    // LITHO_MEDIA_HEADER/4058976011100950307/... and CTA
    // LITHO_AD_CTA/4058976011100950307/SLIDING..., media
    // LITHO_CAROUSEL_CONTENT/<same id>/..., footer
    // LITHO_COALESCED_FOOTER/<same id>... Normal sampled
    // rows carry LITHO_MEDIA_HEADER / LITHO_MEDIA_CONTENT /
    // LITHO_FULL_HEIGHT_SINGLE_MEDIA / LITHO_GAP_HEADER /
    // LITHO_COALESCED_FOOTER with their own ids and never a
    // LITHO_AD_* key. Gate: an id is proven ad ONLY by a
    // LITHO_AD_* row; then every row with that id collapses
    // (header/media/actions/caption/CTA). No LITHO_AD_*
    // proof -> id never collapses here. Safe mode otherwise
    // unchanged (label rows still collapse alone, tall rows
    // never collapse by label, tail/orphan off).
    private static final java.util.Set<String> provenAdMediaIds =
            java.util.Collections.synchronizedSet(
                    new java.util.LinkedHashSet<String>());
    // Rows collapsed by key grouping: row -> proven id.
    // On recycle the row's current keys no longer contain
    // that id -> restore (bind hook never fires for feed
    // rows, sweep is the discriminating event).
    private static final java.util.WeakHashMap<View, String>
            keyCollapsedRows =
            new java.util.WeakHashMap<View, String>();
    private static final java.util.concurrent.atomic.AtomicInteger
            keyCollapsedTotal =
            new java.util.concurrent.atomic.AtomicInteger();
    // 1.7fix45: when alpha prehide was applied, for
    // heldMs evidence distinguishing module alpha delay
    // from network image delay (393K/s: image late with
    // no alpha-restore record = network, not module).
    private static final java.util.WeakHashMap<View, Long>
            alphaZeroSince =
            new java.util.WeakHashMap<View, Long>();
    private static final java.util.concurrent.atomic.AtomicInteger
            alphaRestoreTotal =
            new java.util.concurrent.atomic.AtomicInteger();
    private static final java.util.concurrent.atomic.AtomicInteger
            keyRestoredTotal =
            new java.util.concurrent.atomic.AtomicInteger();
    private static volatile java.lang.reflect.Field[] lithoViewFields;
    private static final java.util.concurrent.ConcurrentHashMap<Class<?>, Object>
            lithoKeyFields =
            new java.util.concurrent.ConcurrentHashMap<Class<?>, Object>();

    // 1.7fix45 perf: same key strings re-parsed every
    // pre-draw/sweep pass; cache parse by string (bounded).
    private static final java.util.concurrent.ConcurrentHashMap<String, String[]>
            lithoKeyParseCache =
            new java.util.concurrent.ConcurrentHashMap<String, String[]>();
    private static final String[] LITHO_KEY_NONE = new String[0];

    // Parse "LITHO_<TYPE>/<digits>..." -> {type, id} or null.
    private static String[] parseLithoKey(Object v) {
        if (!(v instanceof String)) return null;
        String s = (String) v;
        String[] cached = lithoKeyParseCache.get(s);
        if (cached != null)
            return cached.length == 0 ? null : cached;
        String[] parsed = parseLithoKeyInner(s);
        if (lithoKeyParseCache.size() > 512)
            lithoKeyParseCache.clear();
        lithoKeyParseCache.put(s,
                parsed == null ? LITHO_KEY_NONE : parsed);
        return parsed;
    }

    private static String[] parseLithoKeyInner(String s) {
        if (!s.startsWith("LITHO_")) return null;
        int slash = s.indexOf('/');
        if (slash <= 6) return null;
        int i = slash + 1;
        while (i < s.length() && Character.isDigit(s.charAt(i))) i++;
        // 1.7fix38: FULL_HEIGHT_SINGLE_MEDIA keys carry a
        // 9-digit id (fix37 diag: .../377541665 ad row,
        // .../404999140 normal rows) -- the >=10 gate
        // rejected every full-height unit, ad leaked
        // whole. Relax to >=6; proof gate unchanged
        // (LITHO_AD_* or exact sponsored label only), so
        // normal 9-digit rows never collapse unproven.
        if (i - slash - 1 < 6) return null;
        return new String[]{s.substring(0, slash),
                s.substring(slash + 1, i)};
    }

    // All LITHO keys in a row's LithoView ComponentTrees.
    private static java.util.List<String[]> rowLithoKeys(View row) {
        java.util.List<String[]> out = new ArrayList<String[]>();
        try {
            java.lang.reflect.Field[] lvf = lithoViewFields;
            if (lvf == null) {
                Class<?> lc = Class.forName(
                        "com.facebook.litho.LithoView", false, loader);
                java.util.List<java.lang.reflect.Field> tmp =
                        new ArrayList<java.lang.reflect.Field>();
                for (String fn : new String[]{"A00", "A01", "A02"}) {
                    try { tmp.add(lc.getField(fn)); }
                    catch (Throwable ignored) {}
                }
                lvf = tmp.toArray(new java.lang.reflect.Field[0]);
                lithoViewFields = lvf;
            }
            // 1.7fix38 perf: feed rows are LithoViews;
            // direct field read, no stack allocation.
            if ("com.facebook.litho.LithoView".equals(
                    row.getClass().getName())) {
                for (java.lang.reflect.Field f : lvf) {
                    try {
                        Object tree = f.get(row);
                        if (tree == null) continue;
                        Object kf = lithoKeyFields.get(
                                tree.getClass());
                        if (kf == null) {
                            kf = Boolean.FALSE;
                            for (Class<?> c = tree.getClass();
                                    c != null; c = c.getSuperclass()) {
                                try {
                                    java.lang.reflect.Field g =
                                            c.getDeclaredField("A0G");
                                    g.setAccessible(true);
                                    kf = g;
                                    break;
                                } catch (NoSuchFieldException e) {}
                            }
                            lithoKeyFields.put(tree.getClass(), kf);
                        }
                        if (kf instanceof java.lang.reflect.Field) {
                            String[] key = parseLithoKey(
                                    ((java.lang.reflect.Field) kf)
                                            .get(tree));
                            if (key != null) out.add(key);
                        }
                    } catch (Throwable ignored) {}
                }
                return out;
            }
            java.util.ArrayDeque<View> stack =
                    new java.util.ArrayDeque<View>();
            stack.push(row);
            int budget = 160, litho = 0;
            while (!stack.isEmpty() && budget-- > 0 && litho < 4) {
                View v = stack.pop();
                if ("com.facebook.litho.LithoView".equals(
                        v.getClass().getName())) {
                    litho++;
                    for (java.lang.reflect.Field f : lvf) {
                        try {
                            Object tree = f.get(v);
                            if (tree == null) continue;
                            Object kf = lithoKeyFields.get(
                                    tree.getClass());
                            if (kf == null) {
                                kf = Boolean.FALSE;
                                for (Class<?> c = tree.getClass();
                                        c != null; c = c.getSuperclass()) {
                                    try {
                                        java.lang.reflect.Field g =
                                                c.getDeclaredField("A0G");
                                        g.setAccessible(true);
                                        kf = g;
                                        break;
                                    } catch (NoSuchFieldException e) {}
                                }
                                lithoKeyFields.put(tree.getClass(), kf);
                            }
                            if (kf instanceof java.lang.reflect.Field) {
                                String[] key = parseLithoKey(
                                        ((java.lang.reflect.Field) kf)
                                                .get(tree));
                                if (key != null) out.add(key);
                            }
                        } catch (Throwable ignored) {}
                    }
                }
                // 1.7fix38 anti-flash: pre-draw runs this per
                // frame; a LithoView's key is on itself, its
                // internal subtree carries no row keys. Prune
                // descent so a LithoView row costs one pop.
                if (v instanceof ViewGroup
                        && !"com.facebook.litho.LithoView".equals(
                                v.getClass().getName())) {
                    ViewGroup g = (ViewGroup) v;
                    for (int i = g.getChildCount() - 1; i >= 0; i--)
                        stack.push(g.getChildAt(i));
                }
            }
        } catch (Throwable ignored) {}
        return out;
    }

    // 1.7fix38 header proof: CTA proof arrives late (diag
    // 21:26:04 header/media visible, hide 21:26:05 only
    // when LITHO_AD_CTA row attached) -- that gap is the
    // flash Zen sees. A MEDIA_HEADER row carrying an exact
    // kind-1 sponsored label proves its own id at header
    // bind time. Normal headers never carry that label.
    // Checked row+id cached; label binds with the header
    // component, CTA proof remains the fallback.
    private static final java.util.WeakHashMap<View, String>
            headerProofChecked =
            new java.util.WeakHashMap<View, String>();

    private static boolean rowHasSponsoredLabel(View row) {
        try {
            java.util.ArrayDeque<View> stack =
                    new java.util.ArrayDeque<View>();
            stack.push(row);
            int budget = 320;
            while (!stack.isEmpty() && budget-- > 0) {
                View v = stack.pop();
                String l = anyViewLabel(v);
                if (l != null && adLabelKind(l) == 1)
                    return true;
                if (v instanceof ViewGroup) {
                    ViewGroup g = (ViewGroup) v;
                    for (int i = g.getChildCount() - 1; i >= 0; i--)
                        stack.push(g.getChildAt(i));
                }
            }
        } catch (Throwable ignored) {}
        return false;
    }

    private static boolean rowHasFeedbackOrStrongCta(View row) {
        try {
            java.util.ArrayDeque<View> stack =
                    new java.util.ArrayDeque<View>();
            stack.push(row);
            int budget = 320;
            while (!stack.isEmpty() && budget-- > 0) {
                View v = stack.pop();
                String l = anyViewLabel(v);
                if (l != null && (isAdFeedbackLabel(l)
                        || isStrongAdLabel(l)))
                    return true;
                if (v instanceof ViewGroup) {
                    ViewGroup g = (ViewGroup) v;
                    for (int i = g.getChildCount() - 1; i >= 0; i--)
                        stack.push(g.getChildAt(i));
                }
            }
        } catch (Throwable ignored) {}
        return false;
    }

    private static void proveAdMediaId(String id) {
        synchronized (provenAdMediaIds) {
            if (provenAdMediaIds.add(id)
                    && provenAdMediaIds.size() > 300) {
                java.util.Iterator<String> it =
                        provenAdMediaIds.iterator();
                it.next(); it.remove();
            }
        }
    }

    // 1.7fix38 anti-flash: the 300ms sweep cadence left a
    // proven ad row visible up to 300ms (Zen: still a bit,
    // a bit of flicker). A pre-draw listener collapses
    // proven-id rows before their first drawn frame.
    // Key scan is pruned (LithoView row = one pop), normal
    // rows are never prehidden or collapsed here.
    private static final java.util.WeakHashMap<ViewGroup, Boolean>
            lithoPreDrawInstalled =
            new java.util.WeakHashMap<ViewGroup, Boolean>();
    private static volatile boolean lithoPreDrawBusy;
    // 1.7fix38 perf: fix36 pre-draw scanned every frame
    // (reflection + list/set allocation per row at 60fps)
    // -- Zen: slight lag, white areas. Throttle to 50ms
    // and skip when the child signature (identities +
    // tops) is unchanged; a proven ad row is still caught
    // within one throttle window, no 300ms flash return.
    private static volatile long lithoPreDrawLastMs;
    private static volatile int lithoPreDrawLastSig;

    private static void installLithoPreDraw(final ViewGroup rv) {
        try {
            if (!rv.getClass().getName().contains("MainFeed"))
                return;
            synchronized (lithoPreDrawInstalled) {
                if (lithoPreDrawInstalled.containsKey(rv))
                    return;
                lithoPreDrawInstalled.put(rv, Boolean.TRUE);
            }
            rv.getViewTreeObserver().addOnPreDrawListener(
                    new android.view.ViewTreeObserver
                            .OnPreDrawListener() {
                @Override public boolean onPreDraw() {
                    if (lithoPreDrawBusy) return true;
                    long now = android.os.SystemClock.uptimeMillis();
                    if (now - lithoPreDrawLastMs < 40) return true; // 1.7fix45: rollback to fix45 40ms (fix46 every-frame lagged)
                    // 1.7fix45: NO signature gate. Litho
                    // text/keys bind late into a row with
                    // unchanged identity/height/visibility;
                    // the sig gate skipped every later
                    // pre-draw, so the suggested-users card
                    // (diag source=sweep h=949) and ads
                    // flashed until the 300ms sweep. The
                    // 40ms throttle + per-row caches bound
                    // cost; always scan when shown.
                    lithoPreDrawLastMs = now;
                    lithoPreDrawBusy = true;
                    try {
                        if (rv.isShown()) {
                            sweepLithoAdGroups(rv);
                            // 1.7fix45: suggested-users card
                            // only collapsed in the 300ms
                            // sweep (diag 22:03:33 source=
                            // sweep) -- visible flash first.
                            // Exact-evidence check here, in
                            // pre-draw, same proof as sweep.
                            predrawSuggestedUsers(rv);
                        }
                    } catch (Throwable ignored) {}
                    lithoPreDrawBusy = false;
                    return true;
                }
            });
            diag("adblock litho predraw installed"
                    + " ver=1.7fix45 rv="
                    + rv.getClass().getName());
        } catch (Throwable ignored) {}
    }

    private static volatile long lastLithoSweepMs;
    private static int reCollapseLogCount;

    private static void sweepLithoAdGroups(ViewGroup rv) {
        // 1.7fix45: pre-draw (80ms) and the 300ms sweep both
        // call this; dedupe passes closer than 100ms.
        long nowLitho = android.os.SystemClock.uptimeMillis();
        if (nowLitho - lastLithoSweepMs < 40) return; // 1.7fix45 align predraw
        lastLithoSweepMs = nowLitho;
        try {
            // Feed only: Reels full-screen ad pages keep the
            // existing skip path, never row-collapse here.
            if (!rv.getClass().getName().contains("MainFeed"))
                return;
            int n = rv.getChildCount();
            java.util.List<View> rows = new ArrayList<View>();
            java.util.List<java.util.List<String[]>> keysList =
                    new ArrayList<java.util.List<String[]>>();
            // Pass 1: collect keys, register LITHO_AD_* proof.
            for (int i = 0; i < n; i++) {
                View child = rv.getChildAt(i);
                if (child == null) continue;
                java.util.List<String[]> keys = rowLithoKeys(child);
                rows.add(child);
                keysList.add(keys);
                for (String[] k : keys) {
                    if (k[0].startsWith("LITHO_AD_")) {
                        proveAdMediaId(k[1]);
                    } else if ((k[0].equals("LITHO_MEDIA_HEADER")
                            // 1.7fix38: full-height single-media
                            // unit has header overlaid on the
                            // media row itself; exact sponsored
                            // label on that row proves its id.
                            || k[0].equals(
                                    "LITHO_FULL_HEIGHT_SINGLE_MEDIA"))
                            && !provenAdMediaIds.contains(k[1])) {
                        // 1.7fix45: sponsored label binds
                        // late on full-height rows (diag
                        // tall-row skip x2, Binance); expire
                        // negative check every 100ms (fix45: prove earlier, Zen: ads caught a bit late).
                        String ck = k[1] + "@"
                                + (nowLitho / 100);
                        String checked;
                        synchronized (headerProofChecked) {
                            checked = headerProofChecked.get(child);
                        }
                        if (!ck.equals(checked)) {
                            synchronized (headerProofChecked) {
                                headerProofChecked.put(child, ck);
                            }
                            if (rowHasSponsoredLabel(child))
                                proveAdMediaId(k[1]);
                        }
                    } else if (!provenAdMediaIds
                            .contains(k[1])) {
                        // 1.7fix45 Binance: CTA burned into
                        // creative, no LITHO_AD_* row; the
                        // feedback card / strong CTA exact
                        // text on a keyed row proves its id.
                        String ck = k[1] + "@"
                                + (nowLitho / 100);
                        String checked;
                        synchronized (headerProofChecked) {
                            checked = headerProofChecked
                                    .get(child);
                        }
                        if (!ck.equals(checked)) {
                            synchronized (headerProofChecked) {
                                headerProofChecked.put(
                                        child, ck);
                            }
                            if (rowHasFeedbackOrStrongCta(
                                    child)) {
                                proveAdMediaId(k[1]);
                                diag("adblock litho-ad prove"
                                        + " ver=1.7fix45 id="
                                        + k[1] + " key=" + k[0]
                                        + " via=feedback-cta");
                            }
                        }
                    }
                }
            }
            // Pass 2: restore recycled key rows, collapse
            // every row of a proven id.
            for (int i = 0; i < rows.size(); i++) {
                View child = rows.get(i);
                java.util.List<String[]> keys = keysList.get(i);
                java.util.Set<String> ids =
                        new java.util.HashSet<String>();
                for (String[] k : keys) ids.add(k[1]);
                String tracked;
                synchronized (keyCollapsedRows) {
                    tracked = keyCollapsedRows.get(child);
                }
                // 1.7fix38: restore ONLY when current keys
                // explicitly name a different id (true recycle
                // into another post). Empty keys = A0G cleared
                // transiently (Litho unbinds a collapsed row,
                // rebind in flight) -- fix34 restored on empty
                // and the ad came back (keyCollapsed=3
                // keyRestored=3, same id). Same id or empty
                // keeps the row collapsed.
                if (tracked != null && !ids.isEmpty()
                        && !ids.contains(tracked)) {
                    synchronized (keyCollapsedRows) {
                        keyCollapsedRows.remove(child);
                    }
                    boolean collapsed;
                    synchronized (collapsedContainers) {
                        collapsed = collapsedContainers
                                .containsKey(child);
                    }
                    if (collapsed) {
                        restoreGroup(child);
                        synchronized (collapsedContainers) {
                            if (collapsedContainers
                                    .containsKey(child)) {
                                java.util.List<View> self =
                                        new ArrayList<View>();
                                self.add(child);
                                synchronized (collapsedGroups) {
                                    collapsedGroups.put(child, self);
                                }
                                restoreGroup(child);
                            }
                        }
                        int kr = keyRestoredTotal
                                .incrementAndGet();
                        if (kr <= 5 || kr % 50 == 0)
                            diag("adblock litho-ad recycle-restore"
                                    + " ver=1.7fix45 id=" + tracked
                                    + " cur=" + ids
                                    + " total=" + kr);
                    }
                }
                // 1.7fix38 alpha fallback: a visible row at
                // alpha 0 that is neither collapsed nor a
                // proven ad id is residual prehide on a
                // recycled normal row (white area, image
                // never shows) -- restore alpha. Network
                // placeholder rows keep alpha 1 and show
                // IG's own retry text, untouched here.
                boolean anyProven = false;
                for (String[] k : keys)
                    if (provenAdMediaIds.contains(k[1]))
                        anyProven = true;
                if (!anyProven && child.getAlpha() < 0.05f
                        && child.getVisibility() == View.VISIBLE
                        && child.getHeight() > 0) {
                    boolean coll;
                    synchronized (collapsedContainers) {
                        coll = collapsedContainers
                                .containsKey(child);
                    }
                    // 1.7fix45: stale collapsed state must
                    // not block alpha restore on a row that
                    // is visibly laid out (height>0) with
                    // explicit non-proven keys -- that was
                    // the residual white area (fix38 diag
                    // alpha-restore=0). Collapsed ad rows
                    // sit at height 0, untouched here.
                    // 1.7fix45: Zen clarified images appear
                    // late (not flicker). A laid-out visible
                    // row whose keys are still empty (Litho
                    // rebind in flight) waited for keys
                    // before alpha restore -- image delayed.
                    // Restore when not collapsed, or keys
                    // explicitly non-proven; tracked key-
                    // collapsed ad rows stay hidden.
                    if (!coll || !ids.isEmpty()
                            || tracked == null) {
                        synchronized (adPageHiddenAlpha) {
                            adPageHiddenAlpha.remove(child);
                        }
                        try { child.setAlpha(1f); }
                        catch (Throwable ignored) {}
                        long heldMs = -1;
                        synchronized (alphaZeroSince) {
                            Long since = alphaZeroSince
                                    .remove(child);
                            if (since != null) heldMs =
                                android.os.SystemClock
                                    .uptimeMillis() - since;
                        }
                        int ar = alphaRestoreTotal
                                .incrementAndGet();
                        if (ar <= 10 || ar % 20 == 0)
                            diag("adblock alpha-restore"
                                    + " ver=1.7fix45 h="
                                    + child.getHeight()
                                    + " heldMs=" + heldMs
                                    + " total=" + ar);
                    }
                }
                for (String[] k : keys) {
                    if (!provenAdMediaIds.contains(k[1])) continue;
                    boolean wasCollapsed;
                    synchronized (collapsedContainers) {
                        wasCollapsed = collapsedContainers
                                .containsKey(child);
                    }
                    int h = child.getHeight();
                    // 1.7fix38 alpha prehide, proven-id rows
                    // only: register original alpha first so
                    // collapseRow captures it (1.6bug31) and a
                    // recycled normal row restores visible.
                    if (!wasCollapsed) {
                        synchronized (adPageHiddenAlpha) {
                            if (!adPageHiddenAlpha
                                    .containsKey(child))
                                adPageHiddenAlpha.put(child,
                                        child.getAlpha());
                        }
                        if (child.getAlpha() > 0f) {
                            try { child.setAlpha(0f); }
                            catch (Throwable ignored) {}
                            synchronized (alphaZeroSince) {
                                alphaZeroSince.put(child,
                                    android.os.SystemClock
                                        .uptimeMillis());
                            }
                        }
                    }
                    // 1.7fix45: already collapsed at 0/GONE:
                    // re-applying layout params + alpha every
                    // pass is layout churn (image flicker).
                    if (!(wasCollapsed && h == 0
                            && child.getVisibility()
                                    != View.VISIBLE))
                        collapseRow(child);
                    synchronized (keyCollapsedRows) {
                        keyCollapsedRows.put(child, k[1]);
                    }
                    if (!wasCollapsed) {
                        int total = keyCollapsedTotal
                                .incrementAndGet();
                        if (total <= 10 || total % 50 == 0)
                            diag("adblock litho-ad hide"
                                    + " ver=1.7fix45 id=" + k[1]
                                    + " key=" + k[0] + " h=" + h
                                    + " total=" + total);
                    }
                    break;
                }
            }
        } catch (Throwable ignored) {}
    }

    // 1.7fix45: pre-draw suggested-users card check.
    // Same exact proof as the sweep path (title 为你推荐/
    // Suggested for you + 查看全部/See all + follow-card
    // evidence in-row or next row); title alone never
    // collapses, suggested POSTS untouched. Per-row
    // cache (height+childCount+litho keys) so unchanged
    // rows are not rescanned every pre-draw window; the
    // 300ms sweep remains the fallback.
    private static final java.util.WeakHashMap<View, String>
            sugUsersChecked =
            new java.util.WeakHashMap<View, String>();

    private static void predrawSuggestedUsers(ViewGroup rv) {
        try {
            for (int i = 0; i < rv.getChildCount(); i++) {
                View child = rv.getChildAt(i);
                if (child == null
                        || child.getVisibility() != View.VISIBLE
                        || child.getHeight() <= 200) continue;
                synchronized (collapsedContainers) {
                    if (collapsedContainers.containsKey(child))
                        continue;
                }
                StringBuilder sb = new StringBuilder();
                sb.append(child.getHeight()).append(':')
                  .append(child instanceof ViewGroup
                          ? ((ViewGroup) child).getChildCount()
                          : 0);
                for (String[] k : rowLithoKeys(child))
                    sb.append(':').append(k[0])
                      .append('/').append(k[1]);
                String sig = sb.toString();
                // 1.7fix45: Litho text binds late without
                // height/key change; a cached negative hid
                // the card until sweep (flash). Expire the
                // cache after 250ms so late-bound title/
                // see-all/follow text is rescanned.
                long nowSug = android.os.SystemClock
                        .uptimeMillis();
                synchronized (sugUsersChecked) {
                    String prev = sugUsersChecked.get(child);
                    if (prev != null
                            && prev.startsWith(sig + "@")) {
                        long at = 0;
                        try {
                            at = Long.parseLong(prev
                                    .substring(sig.length() + 1));
                        } catch (Throwable ignored) {}
                        if (nowSug - at < 50) continue;
                    }
                    sugUsersChecked.put(child,
                            sig + "@" + nowSug);
                }
                boolean title = false, seeAll = false,
                        follow = false;
                java.util.ArrayDeque<View> stack =
                        new java.util.ArrayDeque<View>();
                stack.push(child);
                int budget = 320;
                while (!stack.isEmpty() && budget-- > 0) {
                    View v = stack.pop();
                    try {
                        java.util.HashSet<String> exact =
                                new java.util.HashSet<String>();
                        if (v instanceof TextView) {
                            CharSequence t =
                                    ((TextView) v).getText();
                            if (t != null)
                                exact.add(t.toString().trim());
                        }
                        CharSequence cd =
                                v.getContentDescription();
                        if (cd != null)
                            exact.add(cd.toString().trim());
                        String rt = reflectedText(v);
                        if (rt != null) exact.add(rt);
                        if (exact.contains("为你推荐")
                                || exact.contains(
                                        "Suggested for you"))
                            title = true;
                        else if (exact.contains("查看全部")
                                || exact.contains("See all"))
                            seeAll = true;
                        else if (exact.contains("关注")
                                || exact.contains("Follow"))
                            follow = true;
                    } catch (Throwable ignored) {}
                    if (title && seeAll) break; // tall-row evidence below
                    if (v instanceof ViewGroup) {
                        ViewGroup g = (ViewGroup) v;
                        for (int j = g.getChildCount() - 1;
                                j >= 0; j--)
                            stack.push(g.getChildAt(j));
                    }
                }
                if (!title || !seeAll) {
                    // 1.7fix45: partial evidence = text
                    // still binding; drop negative cache
                    // so next pre-draw window rescans.
                    if (title || seeAll) {
                        synchronized (sugUsersChecked) {
                            sugUsersChecked.remove(child);
                        }
                    }
                    continue;
                }
                java.util.List<View> rows =
                        new ArrayList<View>();
                rows.add(child);
                // 1.7fix45: title+see-all inside one tall
                // row (>400; card ~949) is card-specific;
                // suggested-post headers are short and
                // carry no 查看全部. Follow text binds
                // last, waiting for it caused the flash.
                boolean cardEvidence = follow
                        || child.getHeight() > 400;
                if (!cardEvidence
                        && i + 1 < rv.getChildCount()) {
                    View sib = rv.getChildAt(i + 1);
                    if (sib != null && !isStoryRow(sib)
                            && !isNextPostHeader(sib)
                            && (subtreeHasExactText(sib, "关注")
                                || subtreeHasExactText(
                                        sib, "Follow"))
                            && (subtreeHasExactText(
                                        sib, "为你推荐")
                                || subtreeHasExactText(sib,
                                        "Suggested for you"))) {
                        rows.add(sib);
                        cardEvidence = true;
                    }
                }
                if (!cardEvidence) continue;
                StringBuilder heights = new StringBuilder();
                boolean anyNew = false;
                for (View row : rows) {
                    if (heights.length() > 0)
                        heights.append(',');
                    heights.append(row.getHeight());
                    if (collapseRow(row)) anyNew = true;
                }
                synchronized (collapsedGroups) {
                    collapsedGroups.put(child, rows);
                }
                if (anyNew) {
                    rv.requestLayout();
                    adViewHidden++;
                    diag("adblock view-label hide #"
                            + adViewHidden
                            + " label=为你推荐用户卡"
                            + " source=predraw ver=1.7fix45"
                            + " rows=" + rows.size()
                            + " heights=[" + heights + "]");
                }
            }
        } catch (Throwable ignored) {}
    }

    private static void onBindItemView(final Object adapter,
            final View itemView, final int position) {
        try { onBindItemViewInner(adapter, itemView, position); }
        catch (Throwable ignored) {}
    }

    private static void onBindItemViewInner(final Object adapter,
            final View itemView, final int position) {
        // 1.7fix25 SAFE MODE restore-only: bind is the
        // discriminating recycle event. Only rows carrying
        // stale collapse state are scanned; all other binds
        // return immediately (no lag, no prehide collapse).
        boolean stale;
        synchronized (collapsedContainers) {
            stale = collapsedContainers.containsKey(itemView);
        }
        if (!stale) {
            synchronized (collapsedGroups) {
                stale = collapsedGroups.containsKey(itemView);
            }
        }
        if (!stale) return;
        // Scan subtree (cap 200 nodes) for sponsored label.
        View foundLabel = null;
        String foundText = null;
        java.util.ArrayDeque<View> stack = new java.util.ArrayDeque<View>();
        stack.push(itemView);
        int budget = 200;
        while (!stack.isEmpty() && budget-- > 0) {
            View v = stack.pop();
            String label = sponsoredSweepLabel(v);
            if (label != null && !(adLabelKind(label) == 2
                    && !isStrongAdLabel(label))) {
                foundLabel = v; foundText = label; break;
            }
            if (v instanceof ViewGroup) {
                ViewGroup g = (ViewGroup) v;
                for (int i = g.getChildCount() - 1; i >= 0; i--) {
                    stack.push(g.getChildAt(i));
                }
            }
        }
        if (foundLabel == null) {
            // 1.7fix13: NEVER collapse by adapter position.
            // sponsoredPositions only grew, feed positions
            // shift as units insert/load, and every row
            // within 7 of a once-sponsored position got
            // collapsed at bind -- short text rows were
            // exempt (isHeaderLikeRow) but tall media rows
            // were eaten, leaving stacked caption/date
            // text (Zen 2026-12-24 recording). Position
            // proximity is not ad proof. Ad body rows are
            // collapsed by the header group expansion /
            // sweep / tail-extend with label evidence.
            // A row (re)bound to content with no ad label
            // is normal until proven otherwise: restore
            // any stale collapse state unconditionally
            // (media rows carry no header text, so the old
            // subtreeHasNormalHeader gate never restored
            // recycled media rows).
            boolean collapsed;
            synchronized (collapsedContainers) {
                collapsed = collapsedContainers.containsKey(itemView);
            }
            boolean wasHeader;
            synchronized (collapsedGroups) {
                wasHeader = collapsedGroups.containsKey(itemView);
            }
            if (collapsed || wasHeader) {
                diag("adblock bind recycle-restore ver=1.7fix45 pos="
                        + position);
                restoreGroup(itemView);
                // restoreGroup only walks the group keyed
                // by this row; if this row was a member of
                // another group, clear its own state too.
                synchronized (collapsedContainers) {
                    if (collapsedContainers.containsKey(itemView)) {
                        java.util.List<View> self =
                                new ArrayList<View>();
                        self.add(itemView);
                        synchronized (collapsedGroups) {
                            collapsedGroups.put(itemView, self);
                        }
                        restoreGroup(itemView);
                    }
                }
            }
            return;
        }
        // 1.7fix25: label still present at bind = still an
        // ad row; keep collapsed, sweep owns collapsing.
        diag("adblock bind keep-collapsed ver=1.7fix45 label="
                + foundText + " pos=" + position);
        if (true) return;
        synchronized (sponsoredPositions) {
            java.util.Set<Integer> set = sponsoredPositions.get(adapter);
            if (set == null) {
                set = new java.util.HashSet<Integer>();
                sponsoredPositions.put(adapter, set);
            }
            set.add(position);
        }
        final View label = foundLabel;
        final String labelText = foundText;
        synchronized (adLabelContainers) {
            adLabelContainers.put(label, itemView);
        }
        // Collapse header row right now, before draw.
        boolean newly = collapseRow(itemView);
        synchronized (collapsedGroups) {
            if (!collapsedGroups.containsKey(itemView)) {
                java.util.List<View> rows = new ArrayList<View>();
                rows.add(itemView);
                collapsedGroups.put(itemView, rows);
            }
        }
        if (newly) {
            bindHidden++;
            if (bindHidden <= 20 || bindHidden % 10 == 0) {
                diag("adblock bind hide #" + bindHidden
                        + " label=" + labelText + " pos=" + position);
            }
            if (!adToastShown) {
                adToastShown = true;
            }
        }
        // test27: if siblings are already attached (partially
        // visible / just offscreen), collapse the whole group now,
        // synchronously at bind, instead of waiting for pre-draw.
        try { collapseForLabel(label, labelText, 0, "bind-prehide"); }
        catch (Throwable ignored) {}
        // Expand to sibling body rows before draw: post runs after
        // attach; pre-draw runs after layout, before the frame is
        // drawn, so body rows never flash either.
        itemView.post(new Runnable() {
            @Override public void run() {
                try {
                    if (adLabelString(label) == null) return;
                    final android.view.ViewTreeObserver vto =
                            itemView.getViewTreeObserver();
                    if (vto != null && vto.isAlive()) {
                        vto.addOnPreDrawListener(
                                new android.view.ViewTreeObserver
                                        .OnPreDrawListener() {
                            @Override public boolean onPreDraw() {
                                try {
                                    android.view.ViewTreeObserver o =
                                            itemView.getViewTreeObserver();
                                    if (o != null && o.isAlive()) {
                                        o.removeOnPreDrawListener(this);
                                    }
                                } catch (Throwable ignored) {}
                                try {
                                    collapseForLabel(label, labelText,
                                            0, "bind");
                                } catch (Throwable ignored) {}
                                return true;
                            }
                        });
                    } else {
                        collapseForLabel(label, labelText, 0, "bind");
                    }
                } catch (Throwable ignored) {}
            }
        });
    }

    // Restore a collapsed row group keyed by its header container.
    private static void restoreGroup(View container) {
        java.util.List<View> rows;
        synchronized (collapsedGroups) { rows = collapsedGroups.remove(container); }
        if (rows == null || rows.isEmpty()) {
            rows = new ArrayList<View>();
            rows.add(container);
        }
        boolean anyRestored = false;
        for (View row : rows) {
            CollapsedState st;
            synchronized (collapsedContainers) {
                st = collapsedContainers.remove(row);
            }
            if (st == null) continue;
            if (st.hasParams) {
                ViewGroup.LayoutParams lp = row.getLayoutParams();
                if (lp != null) {
                    lp.height = st.height;
                    if (lp instanceof ViewGroup.MarginLayoutParams) {
                        ViewGroup.MarginLayoutParams mlp =
                                (ViewGroup.MarginLayoutParams) lp;
                        mlp.topMargin = st.marginTop;
                        mlp.bottomMargin = st.marginBottom;
                        mlp.leftMargin = st.marginLeft;
                        mlp.rightMargin = st.marginRight;
                    }
                }
            }
            row.setPadding(st.padLeft, st.padTop,
                    st.padRight, st.padBottom);
            try { row.setMinimumHeight(st.minHeight); }
            catch (Throwable ignored) {}
            // 1.7fix25: recycled normal row must come back
            // fully: force VISIBLE (captured state may be
            // GONE from a prior collapse cycle).
            row.setVisibility(View.VISIBLE);
            synchronized (adPageHiddenAlpha) {
                adPageHiddenAlpha.remove(row);
            }
            try { row.setAlpha(st.alpha > 0f ? st.alpha : 1f); } catch (Throwable ignored) {}
            try { ViewGroup.LayoutParams lp2 = row.getLayoutParams();
                  if (lp2 != null) row.setLayoutParams(lp2); } catch (Throwable ignored) {}
            row.requestLayout();
            anyRestored = true;
        }
        // 1.6bug32: container itself may be alpha-hidden
        // without being one of the collapsed rows.
        restoreAdPageAlpha(container);
        if (!anyRestored) return;
        if (container.getParent() instanceof View) {
            ((View) container.getParent()).requestLayout();
        }
        adViewRestored++;
        if (adViewRestored <= 5 || adViewRestored % 50 == 0) {
            diag("adblock view-label restore #" + adViewRestored
                    + " container=" + container.getClass().getName()
                    + " rows=" + rows.size());
        }
    }

    private static void onLabelText(final TextView label, CharSequence text) {
        // 1.6bug32: weak CTA alone is not ad proof (normal
        // business posts carry 发送消息/了解更多/...). Do not
        // alpha-hide or collapse for it; a real ad in the
        // same post still triggers via its sponsored label
        // or a strong CTA.
        if (adLabelKind(text) == 2
                && !isStrongAdLabel(text.toString().trim())) {
            return;
        }
        if (isSponsoredLabel(text)) {
            final String labelText = text.toString().trim();
            // 1.6bug28: hide synchronously at bind/setText,
            // before next frame, not after post queue.
            // 1.6bug31: kind-3 Suggested is a normal page
            // header in Reels; never alpha-hide for it.
            try {
                if (adLabelKind(text) <= 2) {
                    View c = findPostContainer(label);
                    // 1.7fix38: never alpha-hide a tall
                    // main-feed media row (normal post
                    // blanked until watchdog); full-screen
                    // Reels pages only.
                    if (c != null && c.getHeight() > 800
                            && !(c.getParent() instanceof ViewGroup
                                && isMainFeedRv(
                                    (ViewGroup) c.getParent())))
                        hideAdPage(c);
                }
            } catch (Throwable ignored) {}
            label.post(new Runnable() {
                @Override public void run() {
                    try { collapseForLabel(label, labelText, 0, "setText"); }
                    catch (Throwable ignored) {}
                }
            });
            return;
        }
        // test28: cleared/empty text during rebind is not a
        // normal header; keep collapsed state stable (anti-flash).
        if (text == null || text.toString().trim().isEmpty()) return;
        // Recycling: only tracked sponsored labels can restore, so
        // ordinary setText calls stay a map lookup.
        boolean tracked;
        synchronized (adLabelContainers) {
            tracked = adLabelContainers.containsKey(label);
        }
        if (!tracked) return;
        label.post(new Runnable() {
            @Override public void run() {
                try {
                    if (isNormalHeaderLabel(label)) {
                        restoreForLabel(label);
                        // 1.6bug32: alpha-hidden but never
                        // collapsed container (skip pending /
                        // collapse failed) must not stay blank
                        // once the label proves normal recycling.
                        try {
                            View c = findPostContainer(label);
                            if (c != null) restoreAdPageAlpha(c);
                        } catch (Throwable ignored) {}
                    }
                } catch (Throwable ignored) {}
            }
        });
    }

    private static View findPostContainer(View label) {
        java.util.List<View> chain = new ArrayList<View>();
        View v = label;
        while (v.getParent() instanceof View) {
            v = (View) v.getParent();
            chain.add(v);
        }
        if (chain.isEmpty()) return null;
        // Direct child of a RecyclerView is the post container.
        View child = label;
        for (View ancestor : chain) {
            if (ancestor.getClass().getName().contains("RecyclerView")) {
                return child == label ? null : child;
            }
            child = ancestor;
        }
        // Fallback: largest ancestor below the root taller than
        // 300dp but not (nearly) the whole window. Never the root.
        View root = chain.get(chain.size() - 1);
        float density = label.getResources().getDisplayMetrics().density;
        int minH = (int) (300 * density);
        View best = null;
        for (View ancestor : chain) {
            if (ancestor == root) continue;
            int h = ancestor.getHeight();
            if (h > minH && (root.getHeight() <= 0
                    || h < root.getHeight() * 0.95f)) {
                best = ancestor; // keep outermost qualifying
            }
        }
        return best;
    }

    // 1.7fix17: Litho label views expose text only via
    // reflective getText() (same drift as fix6 CTA). The
    // suggested-users title/查看全部/关注 are Litho text,
    // so viewHasExactText (TextView+cd only) never matched
    // and fix10 never triggered (diag 06:09 card visible,
    // no hide record). Generic reflected text, cached.
    private static String reflectedText(View v) {
        try {
            if (v instanceof TextView) return null;
            Class<?> c = v.getClass();
            Object cached = getTextMethods.get(c);
            java.lang.reflect.Method m;
            if (cached != null) {
                m = cached == NO_GET_TEXT ? null
                        : (java.lang.reflect.Method) cached;
            } else {
                try { m = c.getMethod("getText"); }
                catch (Throwable t) { m = null; }
                if (m != null && !CharSequence.class
                        .isAssignableFrom(m.getReturnType())) m = null;
                getTextMethods.putIfAbsent(c,
                        m == null ? NO_GET_TEXT : (Object) m);
            }
            if (m != null) {
                Object t = m.invoke(v);
                if (t instanceof CharSequence)
                    return t.toString().trim();
            }
        } catch (Throwable ignored) {}
        return null;
    }

    private static boolean viewHasExactText(View v, String want) {
        try {
            if (v instanceof TextView) {
                CharSequence t = ((TextView) v).getText();
                if (t != null && want.equals(t.toString().trim())) return true;
            }
            CharSequence cd = v.getContentDescription();
            if (cd != null && want.equals(cd.toString().trim()))
                return true;
            return want.equals(reflectedText(v));
        } catch (Throwable ignored) { return false; }
    }

    // 1.6bug24: Reels ViewPager2 preloads the previous/next
    // page as VISIBLE RecyclerView children offset by a full
    // page (top ~= +/-rvH). Height alone cannot tell the
    // current page from a preloaded one; acting on a preloaded
    // ad page would smoothScrollBy a full page and throw the
    // current normal video away onto the ad. A page counts as
    // current only when it is roughly aligned with the
    // viewport and overlaps it by more than half.
    // 1.6bug26: Zen wants the ad never seen at all. The
    // moment a preloaded page is identified as an ad, hide
    // it (alpha 0) while it is still off-screen, then poll
    // at frame cadence and skip on the first pixel of
    // overlap (>0, was >35% in 1.6bug25). Alpha is restored
    // once the page is fully past / recycled so a reused
    // container never stays blank for a normal post. Never
    // scroll while the ad is fully off-screen: that would
    // throw the current normal page away.
    private static final java.util.WeakHashMap<View, Boolean>
            preloadWatching = new java.util.WeakHashMap<View, Boolean>();
    private static final java.util.WeakHashMap<View, Float>
            adPageHiddenAlpha = new java.util.WeakHashMap<View, Float>();
    private static final java.util.WeakHashMap<View, Long>
            adPageHideGen = new java.util.WeakHashMap<View, Long>();
    private static final java.util.concurrent.atomic.AtomicLong
            adHideGenSeq = new java.util.concurrent.atomic.AtomicLong();

    // 1.6bug32: alpha-hide watchdog. Every legitimate hide
    // resolves well inside 16s (preload watch ~14s, skip
    // restore ~8s, grid 1.6s); if a restore path is lost
    // (detached view queueing postDelayed, collapse never
    // landing, container recycled), alpha must not stick
    // on a normal post forever. Scheduled once per hide
    // episode on the main handler, not on the view, so
    // detachment cannot queue it away.
    private static final Handler MAIN_HANDLER =
            new Handler(Looper.getMainLooper());

    private static void hideAdPage(final View container) {
        boolean newly;
        final long gen;
        synchronized (adPageHiddenAlpha) {
            newly = !adPageHiddenAlpha.containsKey(container);
            if (newly) {
                adPageHiddenAlpha.put(container,
                        container.getAlpha());
                gen = adHideGenSeq.incrementAndGet();
                adPageHideGen.put(container, gen);
            } else {
                Long g = adPageHideGen.get(container);
                gen = g == null ? -1 : g;
            }
        }
        try { container.setAlpha(0f); } catch (Throwable ignored) {}
        if (newly) {
            MAIN_HANDLER.postDelayed(new Runnable() {
                @Override public void run() {
                    boolean still;
                    synchronized (adPageHiddenAlpha) {
                        Long g = adPageHideGen.get(container);
                        still = adPageHiddenAlpha
                                .containsKey(container)
                                && g != null && g == gen;
                    }
                    if (still) {
                        diag("adblock alpha watchdog restore"
                                + " container="
                                + container.getClass().getName());
                        restoreAdPageAlpha(container);
                    }
                }
            }, 16000);
        }
    }

    private static void restoreAdPageAlpha(View container) {
        Float prev;
        synchronized (adPageHiddenAlpha) {
            prev = adPageHiddenAlpha.remove(container);
            adPageHideGen.remove(container);
        }
        if (prev != null) {
            try { container.setAlpha(prev); } catch (Throwable ignored) {}
        }
    }

    // 1.6bug27: a watched/hidden container can be recycled
    // to a normal post while alpha=0 (watch lives ~14s).
    // Re-check an ad label still exists in its subtree before
    // hiding/skipping/retrying, else a normal video is
    // blanked and skipped. One-off capped scan, not per frame.
    private static boolean subtreeHasAnyAdLabel(View root) {
        try {
            java.util.ArrayDeque<View> stack =
                    new java.util.ArrayDeque<View>();
            stack.push(root);
            int budget = 2500;
            while (!stack.isEmpty() && budget-- > 0) {
                View v = stack.pop();
                String l = anyViewLabel(v);
                // 1.6bug31: Suggested (kind 3) and generic
                // CTAs (发送消息/了解更多) occur on normal
                // pages; counting them kept a recycled
                // normal page alpha-0 and got it skipped.
                if (l != null && isStrongAdLabel(l)) return true;
                if (v instanceof ViewGroup) {
                    ViewGroup g = (ViewGroup) v;
                    for (int i = g.getChildCount() - 1; i >= 0; i--)
                        stack.push(g.getChildAt(i));
                }
            }
        } catch (Throwable ignored) {}
        return false;
    }

    // Restore only once the page no longer overlaps the
    // viewport; if the skip did not take, stay hidden and
    // retry instead of flashing the ad.
    // forward=true: land on page after the ad (dy=bottom,
    // exact even when top already negative mid-scroll).
    // forward=false: land on page before it (dy=top-rvH).
    // 1.6bug26 chose by top sign at retry time, so a forward
    // skip whose top had gone negative retried BACKWARD.
    // 1.6bug39: jump with the pager's own API. Synthetic
    // swipe never moved the pager (diag 18:08 labelTop
    // frozen through 4 swipes) and smoothScrollBy snaps
    // back. scrollToPosition(pos+-1) is instant, snap-
    // aligned, cannot bounce. ViewPager2 ancestor first.
    private static int childAdapterPos(ViewGroup rv, View child) {
        try {
            Object r = rv.getClass().getMethod(
                    "getChildAdapterPosition", View.class)
                    .invoke(rv, child);
            if (r instanceof Integer && (Integer) r >= 0)
                return (Integer) r;
        } catch (Throwable ignored) {}
        try {
            Object r = rv.getClass().getMethod(
                    "getChildLayoutPosition", View.class)
                    .invoke(rv, child);
            if (r instanceof Integer) return (Integer) r;
        } catch (Throwable ignored) {}
        return -1;
    }

    private static View currentRvChild(ViewGroup rv) {
        View best = null;
        int bestAbs = Integer.MAX_VALUE;
        for (int i = 0; i < rv.getChildCount(); i++) {
            View c = rv.getChildAt(i);
            if (c == null || c.getHeight() < rv.getHeight() * 0.5f)
                continue;
            int a = Math.abs(c.getTop());
            if (a < bestAbs) { bestAbs = a; best = c; }
        }
        return best;
    }

    // 1.7fix9: a 9:16 sponsored row inside the home feed is
    // 1920 tall in a 2048 MainFeedRecyclerView (>=0.9*rvH),
    // so every height-only fullscreen test misrouted it to
    // the Reels pager path (diag 12-24 05:30 repeated pager
    // jump scrollBy, ad never collapsed). Feed rows always
    // group-collapse; pager actions never touch MainFeed.
    private static boolean isMainFeedRv(ViewGroup rv) {
        return rv != null && rv.getClass().getName()
                .contains("MainFeedRecyclerView");
    }

    private static boolean jumpPagerPast(ViewGroup rv, View adChild,
            boolean forward, String why) {
        if (isMainFeedRv(rv)) return false;
        try {
            View child = adChild != null
                    && adChild.getParent() == rv
                    ? adChild : currentRvChild(rv);
            if (child == null) {
                diag("adblock pager jump no-child " + why);
                return false;
            }
            int pos = childAdapterPos(rv, child);
            if (pos < 0) {
                // 1.6bug41: Litho page child is not a holder
                // itemView, getChildAdapterPosition=-1 (diag
                // 18:45 no-pos, ad stayed). Position is not
                // needed to leave the page: scroll exact
                // page dy, snap aligns. Never early-return.
                int dy = forward ? child.getBottom()
                        : child.getTop() - rv.getHeight();
                if (dy == 0) dy = forward ? rv.getHeight()
                        : -rv.getHeight();
                try {
                    rv.getClass().getMethod("smoothScrollBy",
                            int.class, int.class)
                            .invoke(rv, 0, dy);
                    diag("adblock pager jump via=smooth-nopos dy="
                            + dy + " " + why);
                    return true;
                } catch (Throwable t) {
                    try {
                        rv.getClass().getMethod("scrollBy",
                                int.class, int.class)
                                .invoke(rv, 0, dy);
                        diag("adblock pager jump via=scrollBy-nopos dy="
                                + dy + " " + why);
                        return true;
                    } catch (Throwable t2) {
                        diag("adblock pager jump no-pos fail "
                                + why + " err=" + t2);
                        return false;
                    }
                }
            }
            int target = forward ? pos + 1 : pos - 1;
            if (target < 0) return false;
            // ViewPager2 ancestor: setCurrentItem instant.
            View cur = rv;
            while (cur.getParent() instanceof View) {
                cur = (View) cur.getParent();
                if (cur.getClass().getName().contains("ViewPager2")) {
                    try {
                        cur.getClass().getMethod("setCurrentItem",
                                int.class, boolean.class)
                                .invoke(cur, target, false);
                        diag("adblock pager jump via=viewpager2 pos="
                                + pos + "->" + target + " " + why);
                        return true;
                    } catch (Throwable ignored) {}
                    break;
                }
            }
            try {
                rv.getClass().getMethod("scrollToPosition",
                        int.class).invoke(rv, target);
                diag("adblock pager jump via=scrollToPosition pos="
                        + pos + "->" + target + " " + why);
                // 1.6bug40: scrollToPosition alone did not move
                // Reels pager (diag childTop frozen, no jump
                // line ever). Also smooth-scroll exact page.
                try {
                    int dy = forward ? child.getBottom()
                            : child.getTop() - rv.getHeight();
                    rv.getClass().getMethod("smoothScrollBy",
                            int.class, int.class)
                            .invoke(rv, 0, dy);
                    diag("adblock pager smooth dy=" + dy);
                } catch (Throwable ignored2) {}
                return true;
            } catch (Throwable t) {
                diag("adblock pager jump fail pos=" + pos
                        + " err=" + t);
            }
            // LayoutManager scrollToPositionWithOffset.
            try {
                Object lm = rv.getClass().getMethod(
                        "getLayoutManager").invoke(rv);
                if (lm != null) {
                    lm.getClass().getMethod(
                            "scrollToPositionWithOffset",
                            int.class, int.class)
                            .invoke(lm, target, 0);
                    diag("adblock pager jump via=layoutmanager pos="
                            + pos + "->" + target + " " + why);
                    return true;
                }
            } catch (Throwable ignored) {}
        } catch (Throwable ignored) {}
        return false;
    }

    private static void restoreAdPageWhenPast(final View container,
            final ViewGroup rv, final String label, final int tries,
            final boolean forward) {
        // 1.6bug32: main handler, not container.postDelayed
        // (a detached container queues it until reattach,
        // leaving alpha=0 on a recycled normal page).
        MAIN_HANDLER.postDelayed(new Runnable() {
            @Override public void run() {
                try {
                    int rvH = rv.getHeight();
                    int overlap = Math.min(container.getBottom(), rvH)
                            - Math.max(container.getTop(), 0);
                    if (container.getParent() != rv || rvH <= 0
                            || overlap <= 0) {
                        restoreAdPageAlpha(container);
                        return;
                    }
                    if (!subtreeHasAnyAdLabel(container)) {
                        // Recycled to a normal post: never
                        // keep it hidden or skip it.
                        restoreAdPageAlpha(container);
                        return;
                    }
                    // 1.6bug31: never fight Zen's own
                    // gesture with a retry scroll.
                    if (!userGestureSettled(250)) {
                        if (tries < 20)
                            restoreAdPageWhenPast(container, rv,
                                    label, tries + 1, forward);
                        else restoreAdPageAlpha(container);
                        return;
                    }
                    if (tries < 6) {
                        diag("adblock reels skip-retry label=" + label
                                + " childTop=" + container.getTop()
                                + " try=" + tries);
                        jumpPagerPast(rv, container, forward,
                                "retry");
                        // 1.6bug39: never sit on a black page.
                        // If jump keeps failing, show the ad
                        // (fail-visible) instead of alpha-0.
                        if (tries >= 2) restoreAdPageAlpha(container);
                        restoreAdPageWhenPast(container, rv, label, tries + 1, forward);
                    } else {
                        restoreAdPageAlpha(container);
                    }
                } catch (Throwable ignored) {
                    restoreAdPageAlpha(container);
                }
            }
        }, 350); // 1.6bug39: instant jump settles fast
    }

    private static void watchPreloadedAdPage(final View container,
            final ViewGroup rv, final String label) {
        if (container == null || rv == null) return;
        if (isMainFeedRv(rv)) return; // 1.7fix9 feed row, not a page
        // Hide first, even if already watching: identification
        // alone must make the page invisible before entry.
        hideAdPage(container);
        synchronized (preloadWatching) {
            if (preloadWatching.containsKey(container)) return;
            preloadWatching.put(container, Boolean.TRUE);
        }
        diag("adblock reels preload-watch label=" + label
                + " childTop=" + container.getTop()
                + " rvH=" + rv.getHeight() + " hidden=alpha0");
        final int[] attempts = new int[]{0};
        final Runnable[] self = new Runnable[1];
        self[0] = new Runnable() {
            @Override public void run() {
                try {
                    if (container.getParent() != rv
                            || !container.isShown()
                            || attempts[0]++ > 900) {
                        synchronized (preloadWatching) {
                            preloadWatching.remove(container);
                        }
                        restoreAdPageAlpha(container);
                        return;
                    }
                    // ~every 512ms: recycled-to-normal check.
                    if (attempts[0] % 32 == 0
                            && !subtreeHasAnyAdLabel(container)) {
                        synchronized (preloadWatching) {
                            preloadWatching.remove(container);
                        }
                        restoreAdPageAlpha(container);
                        diag("adblock reels preload-watch label-gone"
                                + " label=" + label);
                        return;
                    }
                    // 1.6bug31/32: Zen is actively dragging /
                    // just flung; wait for the gesture to
                    // settle before skip-scroll (page is
                    // alpha-0 meanwhile, so waiting is safe
                    // and cannot bounce against his swipe).
                    if (!userGestureSettled(250)) {
                        MAIN_HANDLER.postDelayed(self[0], 16);
                        return;
                    }
                    hideAdPage(container);
                    int rvH = rv.getHeight();
                    int top = container.getTop();
                    int overlap = Math.min(container.getBottom(), rvH)
                            - Math.max(top, 0);
                    if (rvH > 0 && overlap > 0) {
                        if (!subtreeHasAnyAdLabel(container)) {
                            synchronized (preloadWatching) {
                                preloadWatching.remove(container);
                            }
                            restoreAdPageAlpha(container);
                            diag("adblock reels preload-watch"
                                    + " label-gone-at-skip label="
                                    + label);
                            return;
                        }
                        long now = System.currentTimeMillis();
                        synchronized (reelsSkippedAt) {
                            Long prev = reelsSkippedAt.get(container);
                            if (prev != null && now - prev < 700) {
                                MAIN_HANDLER.postDelayed(self[0], 16);
                                return;
                            }
                            reelsSkippedAt.put(container, now);
                        }
                        synchronized (preloadWatching) {
                            preloadWatching.remove(container);
                        }
                        // Direction-aware: next ad entering from
                        // below -> land on the page after it;
                        // prev ad entering from above -> land on
                        // the page before it. dy from geometry,
                        // not a fixed page, so a partial swipe
                        // does not overshoot a normal page.
                        diag("adblock reels skip label=" + label
                                + " source=preload-watch"
                                + " childTop=" + top + " rvH=" + rvH
                                + " overlap=" + overlap);
                        jumpPagerPast(rv, container, top >= 0,
                                "preload-watch");
                        restoreAdPageWhenPast(container, rv, label, 0, top >= 0);
                        return;
                    }
                    MAIN_HANDLER.postDelayed(self[0], 16);
                } catch (Throwable ignored) {
                    synchronized (preloadWatching) {
                        preloadWatching.remove(container);
                    }
                    restoreAdPageAlpha(container);
                }
            }
        };
        MAIN_HANDLER.postDelayed(self[0], 16);
    }

    private static boolean isCurrentReelsPage(View child, ViewGroup rv) {
        if (child == null || rv == null) return false;
        int rvH = rv.getHeight();
        if (rvH <= 0) return false;
        int top = child.getTop();
        if (Math.abs(top) >= rvH * 0.5f) return false;
        int overlap = Math.min(child.getBottom(), rvH)
                - Math.max(top, 0);
        return overlap > rvH * 0.5f;
    }

    // Label itself inside the visible window (a preloaded
    // page's label is fully off-screen). Scan path only: the
    // collapse path fires from setText/sweep where the label
    // may be momentarily clipped, so it uses page geometry
    // alone and feed behaviour stays unchanged.
    private static boolean labelOnScreen(View label) {
        try {
            android.graphics.Rect r = new android.graphics.Rect();
            return label.getGlobalVisibleRect(r) && !r.isEmpty();
        } catch (Throwable ignored) { return false; }
    }

    private static void collapseForLabel(final View label,
            final String labelText, final int attempt, final String source) {
        try { collapseForLabelInner(label, labelText, attempt, source); }
        catch (Throwable ignored) {}
    }

    private static void collapseForLabelInner(final View label,
            final String labelText, final int attempt, final String source) {
        if (adLabelString(label) == null) {
            // Rebound already: undo any synchronous alpha
            // hide so the normal post is not left blank.
            try {
                View c = findPostContainer(label);
                if (c != null) restoreAdPageAlpha(c);
            } catch (Throwable ignored) {}
            return;
        }
        // 1.6bug32: common entry gate -- weak CTA alone
        // never collapses/skips, whichever path found it
        // (setText / sweep / bind / reels-scan).
        if (adLabelKind(labelText) == 2
                && !isStrongAdLabel(labelText)) {
            try {
                View c = findPostContainer(label);
                if (c != null) restoreAdPageAlpha(c);
            } catch (Throwable ignored) {}
            return;
        }
        View container = findPostContainer(label);
        if (container == null) {
            if (attempt < 3) {
                label.postDelayed(new Runnable() {
                    @Override public void run() {
                        try { collapseForLabel(label, labelText, attempt + 1, source); }
                        catch (Throwable ignored) {}
                    }
                }, 80);
            } else {
                // 1.6bug31: no container ever found; the
                // setText alpha hide must not stick.
                try {
                    View c = findPostContainer(label);
                    if (c != null) restoreAdPageAlpha(c);
                } catch (Throwable ignored) {}
                if (System.currentTimeMillis() - lastAdSkipLogAt > 5000) {
                    lastAdSkipLogAt = System.currentTimeMillis();
                    diag("adblock view-label no container label=" + labelText
                            + " source=" + source);
                }
            }
            return;
        }
        // 1.7fix3: joined-count subtitle alone is not
        // proof; require the exact Threads header in the
        // same container (sweep re-hits once both bound).
        if (isThreadsJoinedLabel(labelText)
                && !threadsHeaderNear(label, container)) {
            restoreAdPageAlpha(container);
            return;
        }
        // 1.7fix8: 可能认识 alone is not proof; require
        // the cross-promo companion in the same container.
        if (("可能认识".equals(labelText)
                || "People you may know".equalsIgnoreCase(labelText))
                && !pymkCompanionNear(label, container)) {
            restoreAdPageAlpha(container);
            return;
        }
        // CTA/cross-promo gate: only collapse plausible feed cards
        // (near full width; cross-promo header needs a tall card),
        // never unrelated small UI.
        int kind = adLabelKind(adLabelString(label));
        if (kind >= 2) {
            View root = container.getRootView();
            int rootW = root != null ? root.getWidth() : 0;
            float density = label.getResources().getDisplayMetrics().density;
            boolean wide = rootW <= 0 || container.getWidth() >= rootW * 0.5f;
            // test33: promo header row alone is short; the exact
            // 为你精选/获取应用 label + wide gate is the guard.
            if (!wide) {
                restoreAdPageAlpha(container);
                if (System.currentTimeMillis() - lastAdSkipLogAt > 5000) {
                    lastAdSkipLogAt = System.currentTimeMillis();
                    diag("adblock view-label skip implausible label=" + labelText
                            + " kind=" + kind + " source=" + source
                            + " container=" + container.getClass().getName()
                            + " w=" + container.getWidth()
                            + " h=" + container.getHeight() + " rootW=" + rootW);
                }
                return;
            }
        }
        synchronized (adLabelContainers) {
            adLabelContainers.put(label, container);
        }
        // test35: standalone CTA (详细了解/立即安装/获取应用/
        // 了解更多) whose media/header already collapsed:
        // collapse CTA plus up to 3 actions/caption rows on
        // each side, stopping at media/header/story rows.
        // 1.6bug19 Reels: sponsored page is a full-screen
        // ViewPager2/RecyclerView child; collapsing its height
        // breaks pager snapping and the label sits deep in the
        // page tree (Binance ad stayed visible). Hide by
        // auto-scrolling past the page instead.
        // 1.6bug22: CTA (详细了解) on a full-screen Reels page
        // is also an ad page; kind==1-only skip missed it when
        // the sponsored label was ellipsized/unscanned.
        if ((kind == 1 || kind == 2)
                && container.getParent() instanceof ViewGroup
                && container.getParent().getClass().getName()
                        .contains("RecyclerView")) {
            ViewGroup rv = (ViewGroup) container.getParent();
            if (!isMainFeedRv(rv) && rv.getHeight() > 0
                    && container.getHeight() >= rv.getHeight() * 0.9f) {
                // 1.6bug24: preloaded prev/next Reels page
                // (setText/sweep can bind it off-screen): never
                // scroll for it, and never fall through to row
                // collapse either (0-height page breaks pager
                // snapping). It is re-hit once it becomes the
                // current page. Guard lives only in this
                // full-screen branch; the feed row-collapse
                // paths below are untouched.
                if (!isCurrentReelsPage(container, rv)) {
                    long nowOff = System.currentTimeMillis();
                    if (nowOff - lastReelsOffpageLogAt > 5000) {
                        lastReelsOffpageLogAt = nowOff;
                        diag("adblock reels label-offpage label="
                                + labelText + " source=" + source
                                + " childTop=" + container.getTop()
                                + " rvH=" + rv.getHeight());
                    }
                    watchPreloadedAdPage(container, rv, labelText);
                    return;
                }
                long now = System.currentTimeMillis();
                // 1.6bug32: current-page skip had no touch
                // guard -- synthetic scroll during Zen's own
                // drag/fling fought the pager and bounced
                // back. Hide now (invisible), retry the skip
                // once the gesture settles; give up to the
                // sweep after ~12 retries, restoring alpha.
                if (!userGestureSettled(250)) {
                    hideAdPage(container);
                    if (attempt < 12) {
                        final View flabel = label;
                        final String flabelText = labelText;
                        final int fattempt = attempt;
                        final String fsource = source;
                        MAIN_HANDLER.postDelayed(new Runnable() {
                            @Override public void run() {
                                collapseForLabel(flabel, flabelText,
                                        fattempt + 1, fsource);
                            }
                        }, 400);
                    } else {
                        restoreAdPageAlpha(container);
                    }
                    return;
                }
                synchronized (reelsSkippedAt) {
                    Long prev = reelsSkippedAt.get(container);
                    if (prev != null && now - prev < 1200) return; // 1.6bug25 was 4000
                    reelsSkippedAt.put(container, now);
                }
                diag("adblock reels skip label=" + labelText
                        + " source=" + source
                        + " h=" + container.getHeight());
                hideAdPage(container);
                restoreAdPageWhenPast(container, rv, labelText, 0, true);
                final ViewGroup frv = rv;
                final View fcontainer = container;
                frv.post(new Runnable() {
                    @Override public void run() {
                        jumpPagerPast(frv, fcontainer, true,
                                "collapse-current");
                    }
                });
                return;
            }
        }
        // 1.6bug31: Suggested header on a full-screen
        // Reels page is a NORMAL suggested reel. Falling
        // through collapsed the page + next page as feed
        // rows (height 0, pager broken). Feed promo cards
        // (container much shorter than the RV) still
        // collapse below.
        if (kind == 3
                && container.getParent() instanceof ViewGroup
                && container.getParent().getClass().getName()
                        .contains("RecyclerView")) {
            ViewGroup rv3 = (ViewGroup) container.getParent();
            if (!isMainFeedRv(rv3) && rv3.getHeight() > 0
                    && container.getHeight() >= rv3.getHeight() * 0.9f) {
                restoreAdPageAlpha(container);
                return;
            }
        }
        // 1.7fix38 SAFE MODE (Zen 12-24 18:28): a tall
        // feed row (>400) is media; a sponsored/CTA label
        // scanned inside it (diag hide heights=[1920] /
        // [1440]) must never collapse the whole row --
        // that ate aneh.oppa's normal media. Only short
        // label rows (header/CTA) collapse. Full-screen
        // Reels pages already returned above (skip path
        // unchanged); kind-3 cross-promo cards (Threads
        // 1562 / PYMK, exact-companion gated) unaffected.
        // Ad media residue acceptable, eaten normal
        // media is not.
        if (kind <= 2 && container.getHeight() > 400) {
            restoreAdPageAlpha(container);
            if (System.currentTimeMillis() - lastAdSkipLogAt > 5000) {
                lastAdSkipLogAt = System.currentTimeMillis();
                diag("adblock tall-row skip ver=1.7fix45 label="
                        + labelText + " source=" + source
                        + " h=" + container.getHeight());
            }
            return;
        }
        // 1.7fix13: ad feedback card sits BELOW the ad
        // (media row, maybe CTA/actions/caption rows,
        // then this card). Generic kind-1 expansion walks
        // DOWN and would eat the next post; walk UP
        // instead: short ad-tail rows, then the tall
        // media row, stop there (never above the media,
        // the row above it can be the previous post's
        // date/caption). No tall row within reach =
        // collapse the card alone, fail-open.
        // 1.7fix25 SAFE MODE (Zen: normal posts first):
        // feedback walk-up DISABLED; card row alone
        // collapses via the single-row path below.
        if (false && isAdFeedbackLabel(labelText)
                // Card-only row; a tall container already
                // holds the media, walking up from it
                // would eat the previous post.
                && container.getHeight() <= 400
                && container.getParent() instanceof ViewGroup
                && container.getParent().getClass().getName()
                        .contains("RecyclerView")) {
            ViewGroup rv = (ViewGroup) container.getParent();
            int idx = rv.indexOfChild(container);
            if (idx >= 0) {
                java.util.List<View> rows =
                        new ArrayList<View>();
                rows.add(container);
                int shortUp = 0;
                for (int j = idx - 1;
                        j >= 0 && rows.size() < 6; j--) {
                    View sib = rv.getChildAt(j);
                    if (sib == null || isStoryRow(sib)) break;
                    boolean already;
                    synchronized (collapsedContainers) {
                        already = collapsedContainers
                                .containsKey(sib);
                    }
                    int h = sib.getHeight();
                    if (!already && h > 400) {
                        rows.add(0, sib); // ad media row
                        break;
                    }
                    if (already) {
                        // Tail/media already collapsed by
                        // the sponsored path; keep walking
                        // up in case the media is still up.
                        rows.add(0, sib);
                        if (h > 400) break;
                        continue;
                    }
                    if (h <= 0) break;
                    // Short row above the card: ad tail
                    // (CTA/actions/caption) only. A post
                    // header subtitle means we crossed
                    // into another post -- stop, exclude.
                    if (subtreeHasExactText(sib, "为你推荐")
                            || subtreeHasExactText(sib, "原创音频")
                            || subtreeHasExactText(sib,
                                    "Original audio")) break;
                    if (shortUp >= 3) break;
                    shortUp++;
                    rows.add(0, sib);
                    // Sponsored header reached: whole ad
                    // accounted for, stop above it.
                    if (subtreeHasAdKind(sib, 1)) break;
                }
                StringBuilder heights = new StringBuilder();
                boolean anyNew = false;
                for (View row : rows) {
                    if (heights.length() > 0) heights.append(',');
                    heights.append(row.getHeight());
                    if (collapseRow(row)) anyNew = true;
                }
                synchronized (collapsedGroups) {
                    collapsedGroups.put(container, rows);
                    provenGroups.put(rows, Boolean.TRUE);
                }
                if (anyNew) rv.requestLayout();
                if (!anyNew) return;
                adViewHidden++;
                diag("adblock feedback-card hide #"
                        + adViewHidden
                        + " label=" + labelText
                        + " source=" + source
                        + " rows=" + rows.size()
                        + " heights=[" + heights + "]");
                return;
            }
        }
        boolean standaloneCta = kind == 2
                && ("详细了解".equals(labelText)
                    || "立即安装".equals(labelText)
                    || "获取应用".equals(labelText));
        // 1.7fix25 SAFE MODE: CTA neighbor tail
        // DISABLED; CTA row alone collapses below.
        if (false && standaloneCta
                && container.getParent() instanceof ViewGroup
                && container.getParent().getClass().getName()
                        .contains("RecyclerView")) {
            ViewGroup rv = (ViewGroup) container.getParent();
            int idx = rv.indexOfChild(container);
            if (idx >= 0) {
                java.util.List<View> tail = new ArrayList<View>();
                for (int j = idx - 1, n = 0;
                        j >= 0 && n < 3; j--, n++) {
                    View sib = rv.getChildAt(j);
                    if (sib == null || isStoryRow(sib)
                            || isNextPostHeader(sib)
                            || sib.getHeight() > 400
                            || sib.getVisibility() != View.VISIBLE) break;
                    tail.add(0, sib);
                }
                tail.add(container);
                for (int j = idx + 1, n = 0;
                        j < rv.getChildCount() && n < 3; j++, n++) {
                    View sib = rv.getChildAt(j);
                    if (sib == null || isStoryRow(sib)
                            || isNextPostHeader(sib)
                            || sib.getHeight() > 400
                            || sib.getVisibility() != View.VISIBLE) break;
                    tail.add(sib);
                }
                StringBuilder heights = new StringBuilder();
                boolean anyNew = false;
                for (View row : tail) {
                    if (heights.length() > 0) heights.append(',');
                    heights.append(row.getHeight());
                    if (collapseRow(row)) anyNew = true;
                }
                synchronized (collapsedGroups) {
                    collapsedGroups.put(container, tail);
                }
                if (anyNew) rv.requestLayout();
                if (!anyNew) return;
                adViewHidden++;
                diag("adblock cta-tail hide #" + adViewHidden
                        + " label=" + labelText + " source=" + source
                        + " rows=" + tail.size()
                        + " heights=[" + heights + "]");
                return;
            }
        }
        // test34/36: up to 7 rows sponsored, header+4 promo:
        // header/media/CTA/actions/likes/caption/comments.
        // Short actions/caption rows after media are part of
        // this post (they previously remained under a blank
        // gap); stop at story or the next post header.
        java.util.List<View> rows = new ArrayList<View>();
        rows.add(container);
        // 1.7fix25 SAFE MODE: initial group expansion
        // DISABLED. Only the row containing the label
        // itself collapses; neighbor rows (media/tail)
        // are never taken. Ad residue acceptable,
        // eaten normal posts are not (Zen 12-24).
        boolean expandGroup = false;
        if (expandGroup
                && container.getParent() instanceof ViewGroup
                && container.getParent().getClass().getName()
                        .contains("RecyclerView")) {
            ViewGroup rv = (ViewGroup) container.getParent();
            int idx = rv.indexOfChild(container);
            if (idx >= 0) {
                // 1.7fix9: container itself may be the tall
                // media row (header overlaid, 1920); then the
                // CTA/actions/caption tail must still expand.
                boolean seenMedia = container.getHeight() > 400;
                int shortTail = 0;
                int maxRows = kind == 3 ? 5 : 7;
                for (int j = idx + 1;
                        j < rv.getChildCount() && rows.size() < maxRows; j++) {
                    View sib = rv.getChildAt(j);
                    if (sib == null || isStoryRow(sib)) break;
                    // 1.7fix13: unmeasured row (h=0, not yet
                    // laid out) cannot be classified as
                    // header/media/tail; expanding over it
                    // can eat the next normal post. Stop;
                    // sweep re-hits once heights are valid.
                    if (sib.getHeight() <= 0) {
                        boolean already;
                        synchronized (collapsedContainers) {
                            already = collapsedContainers
                                    .containsKey(sib);
                        }
                        if (!already) break;
                    }
                    // 1.7fix25: inside a kind-1 proven
                    // group a weak CTA （联系我们） is
                    // this ad's tail, not a header.
                    boolean cta = subtreeHasStrongCta(sib)
                            || (kind == 1
                                && subtreeHasAnyCta(sib));
                    if (!cta && isNextPostHeader(sib)) break;
                    if (kind != 3 && !cta && isHeaderLikeRow(sib)) {
                        // Before media: next post. After media:
                        // allow caption/date header-like rows
                        // only while shortTail < 2 (1.7fix25:
                        // cap was 4, so an ordinary next-post
                        // header whose avatar cd had not bound
                        // yet was eaten as ad tail, leaving
                        // normal media headless -- hkepc /
                        // by_togawa_farm, Zen 12-24 17:38).
                        // CTA/actions rows are not header-like
                        // (CTA recognised above, actions h>220
                        // or counts-only), so a real ad tail
                        // CTA+actions+caption+date still fits.
                        if (!seenMedia || shortTail >= 2) break;
                        shortTail++;
                    } else if (sib.getHeight() > 400) {
                        // 1.6bug17: a second tall row is the
                        // next post's media (diag rows=6 ate a
                        // 1920 normal post); never expand past
                        // this post's own media.
                        // 1.7fix18: except one long-caption
                        // row after media+actions (kind-1
                        // proven group only).
                        if (seenMedia) {
                            if (!(kind == 1 && shortTail >= 1
                                    && isLongCaptionRow(sib)))
                                break;
                            shortTail++;
                        } else seenMedia = true;
                    } else if (seenMedia && sib.getHeight() > 0
                            && sib.getHeight() <= 400 && !cta) {
                        shortTail++;
                    }
                    rows.add(sib);
                }
            }
        }
        // test34: collapse immediately, no alpha phase.
        StringBuilder heights = new StringBuilder();
        boolean anyNew = false;
        for (View row : rows) {
            if (heights.length() > 0) heights.append(',');
            heights.append(row.getHeight());
            if (collapseRow(row)) anyNew = true;
        }
        // 1.7fix25: fix21 adjacent-group merge REVERTED.
        // Merged groups widen first/last child span across
        // intervening rows as RV recycles; orphan childspan
        // then eats normal media between collapsed rows
        // (Zen 12-24 17:33 white post, no sound). Fragmented
        // groups leak an orphan at worst; eaten normal
        // media is not acceptable.
        synchronized (collapsedGroups) {
            collapsedGroups.put(container, rows);
            if (kind == 1)
                provenGroups.put(rows, Boolean.TRUE);
        }
        if (anyNew && container.getParent() instanceof View) {
            ((View) container.getParent()).requestLayout();
        }
        if (!anyNew) return; // sweep re-hit an already hidden post
        adViewHidden++;
        if (adViewHidden <= 20 || adViewHidden % 10 == 0) {
            diag("adblock view-label hide #" + adViewHidden
                    + " label=" + labelText + " source=" + source
                    + " container=" + container.getClass().getName()
                    + " w=" + container.getWidth()
                    + " rows=" + rows.size()
                    + " heights=[" + heights + "]"
                    + " parent=" + (container.getParent() != null
                        ? container.getParent().getClass().getName() : "none"));
        }
        if (!adToastShown) {
            adToastShown = true;
        }
    }

    // 1.6bug41: Litho/RV rebind restores a collapsed row's
    // height+visibility (diag re-collapse restored h=1080
    // a second after hide = white/ad flash until the next
    // sweep). Guard each collapsed row: any layout that
    // resurrects it re-collapses next frame; alpha 0 (set
    // in collapseRow) covers the gap. Recycling restore
    // removes the state first, so guard then no-ops.
    private static void installCollapseGuard(final View row) {
        synchronized (collapseGuardInstalled) {
            if (collapseGuardInstalled.containsKey(row)) return;
            collapseGuardInstalled.put(row, Boolean.TRUE);
        }
        try {
            row.addOnLayoutChangeListener(
                    new View.OnLayoutChangeListener() {
                @Override public void onLayoutChange(View v,
                        int l, int t, int r, int b, int ol,
                        int ot, int orr, int ob) {
                    boolean collapsed;
                    synchronized (collapsedContainers) {
                        collapsed = collapsedContainers
                                .containsKey(v);
                    }
                    if (!collapsed) return;
                    if (v.getVisibility() != View.VISIBLE
                            && b - t <= 0) return;
                    MAIN_HANDLER.post(new Runnable() {
                        @Override public void run() {
                            boolean still;
                            synchronized (collapsedContainers) {
                                still = collapsedContainers
                                        .containsKey(row);
                            }
                            if (still && (row.getVisibility()
                                            == View.VISIBLE
                                    || row.getHeight() > 0)) {
                                collapseRow(row);
                                if (row.getParent()
                                        instanceof View) {
                                    ((View) row.getParent())
                                            .requestLayout();
                                }
                            }
                        }
                    });
                }
            });
        } catch (Throwable ignored) {}
    }

    // Collapse one row; returns true if newly collapsed.
    private static boolean collapseRow(View row) {
        installCollapseGuard(row);
        synchronized (collapsedContainers) {
            if (collapsedContainers.containsKey(row)) {
                // 1.6bug17: rows collapsed at height 0 (diag
                // heights=[143,0,0]) get height/visibility
                // restored by Litho layout, leaving the ad
                // media+caption on screen (Binance). Re-apply.
                if (row.getVisibility() == View.VISIBLE
                        || row.getHeight() > 0) {
                    ViewGroup.LayoutParams lp0 = row.getLayoutParams();
                    if (lp0 != null) { lp0.height = 0; row.setLayoutParams(lp0); }
                    try { row.setMinimumHeight(0); } catch (Throwable ignored2) {}
                    row.setPadding(0, 0, 0, 0);
                    try { row.setAlpha(0f); } catch (Throwable ignored2) {}
                    row.setVisibility(View.GONE);
                    return true;
                }
                return false;
            }
        }
        CollapsedState st = new CollapsedState();
        st.visibility = row.getVisibility();
        // 1.6bug31: row may already be alpha-0 from the
        // synchronous setText/preload hide; capturing 0 here
        // made restoreGroup resurrect a normal recycled
        // post invisible. Capture the pre-hide alpha.
        synchronized (adPageHiddenAlpha) {
            Float orig = adPageHiddenAlpha.get(row);
            st.alpha = orig != null ? orig : row.getAlpha();
        }
        ViewGroup.LayoutParams lp = row.getLayoutParams();
        st.hasParams = lp != null;
        st.height = lp != null ? lp.height : 0;
        st.measuredHeight = row.getHeight();
        if (lp instanceof ViewGroup.MarginLayoutParams) {
            ViewGroup.MarginLayoutParams mlp =
                    (ViewGroup.MarginLayoutParams) lp;
            st.marginTop = mlp.topMargin;
            st.marginBottom = mlp.bottomMargin;
            st.marginLeft = mlp.leftMargin;
            st.marginRight = mlp.rightMargin;
        }
        st.padTop = row.getPaddingTop();
        st.padBottom = row.getPaddingBottom();
        st.padLeft = row.getPaddingLeft();
        st.padRight = row.getPaddingRight();
        try { st.minHeight = row.getMinimumHeight(); } catch (Throwable ignored) {}
        synchronized (collapsedContainers) {
            if (collapsedContainers.containsKey(row)) return false;
            collapsedContainers.put(row, st);
        }
        // Mutate params in place (no setLayoutParams per row);
        // caller requestLayouts the parent once per group.
        try { row.setMinimumHeight(0); } catch (Throwable ignored) {}
        if (lp != null) {
            lp.height = 0;
            if (lp instanceof ViewGroup.MarginLayoutParams) {
                ViewGroup.MarginLayoutParams mlp =
                        (ViewGroup.MarginLayoutParams) lp;
                mlp.topMargin = 0;
                mlp.bottomMargin = 0;
                mlp.leftMargin = 0;
                mlp.rightMargin = 0;
            }
        }
        row.setPadding(0, 0, 0, 0);
        // 1.6bug41: alpha 0 so a Litho-restored height
        // shows nothing (no white gap) until guard
        // re-collapses; restoreGroup puts st.alpha back.
        try { row.setAlpha(0f); } catch (Throwable ignored) {}
        row.setVisibility(View.GONE);
        // 1.6bug40: Litho rows ignore in-place lp mutation;
        // setLayoutParams forces RV item re-measure (white
        // media area was height retained, content hidden).
        if (lp != null) row.setLayoutParams(lp);
        if (row.getParent() instanceof View)
            ((View) row.getParent()).requestLayout();
        return true;
    }

    private static boolean subtreeHasText(View root) {
        java.util.ArrayDeque<View> stack = new java.util.ArrayDeque<View>();
        stack.push(root);
        int budget = 200;
        while (!stack.isEmpty() && budget-- > 0) {
            View v = stack.pop();
            try {
                if (v instanceof TextView) {
                    CharSequence t = ((TextView) v).getText();
                    if (t != null && t.toString().trim().length() > 0) {
                        return true;
                    }
                }
                CharSequence cd = v.getContentDescription();
                if (cd != null && cd.toString().trim().length() > 0) {
                    return true;
                }
            } catch (Throwable ignored) {}
            if (v instanceof ViewGroup) {
                ViewGroup g = (ViewGroup) v;
                for (int i = g.getChildCount() - 1; i >= 0; i--) {
                    stack.push(g.getChildAt(i));
                }
            }
        }
        return false;
    }


    // Next post header markers (username rows carry these
    // sub-labels; actions/caption rows do not).
    private static boolean isNextPostHeader(View row) {
        try {
            java.util.ArrayDeque<View> stack =
                    new java.util.ArrayDeque<View>();
            stack.push(row);
            int budget = 120;
            while (!stack.isEmpty() && budget-- > 0) {
                View v = stack.pop();
                CharSequence[] cs = new CharSequence[2];
                if (v instanceof TextView) cs[0] = ((TextView) v).getText();
                cs[1] = v.getContentDescription();
                for (CharSequence c : cs) {
                    if (c == null) continue;
                    String t = c.toString().trim();
                    int kind = adLabelKind(t);
                    if (t.equals("为你推荐") || t.equals("原创音频")
                            || t.equalsIgnoreCase("Original audio")
                            || kind == 1 || kind == 3) {
                        return true;
                    }
                    // 1.7fix25: ordinary header rows carry
                    // avatar / more-actions content
                    // descriptions (diag 06:26 tail-probe
                    // texts=[...|oh_hayao的头像|可对这篇
                    // 帖子采取的更多操作]) but no rotating
                    // subtitle, so the check above missed
                    // them and tail-extend ate a 143-high
                    // next-post header (06:26:50 rows=2
                    // [338,143]), splicing two posts.
                    // Actions/caption rows never carry
                    // these markers.
                    if (t.contains("的头像")
                            || t.contains("更多操作")
                            || t.toLowerCase(Locale.US)
                                    .contains("more options")) {
                        return true;
                    }
                }
                if (v instanceof ViewGroup) {
                    ViewGroup g = (ViewGroup) v;
                    for (int i = g.getChildCount() - 1; i >= 0; i--) {
                        stack.push(g.getChildAt(i));
                    }
                }
            }
        } catch (Throwable ignored) {}
        return false;
    }

    // Next post's header row: short row carrying text (username /
    // sponsored label). Media rows are tall, so this stops the
    // sibling walk before eating a normal post.
    private static boolean isHeaderLikeRow(View row) {
        int h = row.getHeight();
        return h > 0 && h <= 220 && subtreeHasText(row);
    }

    // Fail-open capped subtree check for an ad-label kind
    // (2 = CTA such as 立即安装） inside one feed row.
    // 1.6bug32: strong-CTA variant; a weak CTA in the next
    // normal post must not extend a collapsed group into it.
    private static boolean subtreeHasStrongCta(View root) {
        try {
            java.util.ArrayDeque<View> stack =
                    new java.util.ArrayDeque<View>();
            stack.push(root);
            int budget = 200;
            while (!stack.isEmpty() && budget-- > 0) {
                View v = stack.pop();
                String l = anyViewLabel(v);
                if (l != null && adLabelKind(l) == 2
                        && isStrongAdLabel(l)) return true;
                if (v instanceof ViewGroup) {
                    ViewGroup g = (ViewGroup) v;
                    for (int i = g.getChildCount() - 1; i >= 0; i--)
                        stack.push(g.getChildAt(i));
                }
            }
        } catch (Throwable ignored) {}
        return false;
    }

    // 1.7fix25: any exact CTA incl. weak ones
    // (联系我们/Contact us). Weak CTA alone is never
    // ad proof (1.6bug32); this is only consulted
    // inside an already-proven sponsored group, where
    // the CTA row is the ad's own tail (diag 12-24
    // 17:38:16 hide [143,1437], tail-probe h=121
    // texts=[] proven=true media=true: the 联系我们
    // bar bound late, strong-CTA check refused it,
    // CTA+actions+caption stayed visible).
    private static boolean subtreeHasAnyCta(View root) {
        try {
            java.util.ArrayDeque<View> stack =
                    new java.util.ArrayDeque<View>();
            stack.push(root);
            int budget = 200;
            while (!stack.isEmpty() && budget-- > 0) {
                View v = stack.pop();
                String l = anyViewLabel(v);
                if (l != null && adLabelKind(l) == 2)
                    return true;
                if (v instanceof ViewGroup) {
                    ViewGroup g = (ViewGroup) v;
                    for (int i = g.getChildCount() - 1; i >= 0; i--)
                        stack.push(g.getChildAt(i));
                }
            }
        } catch (Throwable ignored) {}
        return false;
    }

    private static boolean subtreeHasAdKind(View root, int kind) {
        try {
            java.util.ArrayDeque<View> stack =
                    new java.util.ArrayDeque<View>();
            stack.push(root);
            int budget = 200;
            while (!stack.isEmpty() && budget-- > 0) {
                View v = stack.pop();
                try {
                    if (v instanceof TextView
                            && adLabelKind(((TextView) v).getText()) == kind) {
                        return true;
                    }
                    if (adLabelKind(v.getContentDescription()) == kind) {
                        return true;
                    }
                } catch (Throwable ignored) {}
                if (v instanceof ViewGroup) {
                    ViewGroup g = (ViewGroup) v;
                    for (int i = g.getChildCount() - 1; i >= 0; i--) {
                        stack.push(g.getChildAt(i));
                    }
                }
            }
        } catch (Throwable ignored) {}
        return false;
    }


    private static boolean isStoryRow(View row) {
        try {
            String cls = row.getClass().getName().toLowerCase(Locale.US);
            if (cls.contains("story")) return true;
            java.util.ArrayDeque<View> stack =
                    new java.util.ArrayDeque<View>();
            stack.push(row);
            int budget = 200;
            while (!stack.isEmpty() && budget-- > 0) {
                View v = stack.pop();
                CharSequence t = v instanceof TextView
                        ? ((TextView) v).getText() : null;
                CharSequence cd = v.getContentDescription();
                for (CharSequence c : new CharSequence[]{t, cd}) {
                    if (c == null) continue;
                    String s = c.toString();
                    if (s.contains("快拍")
                            || s.toLowerCase(Locale.US).contains("story")) {
                        return true;
                    }
                }
                if (v instanceof ViewGroup) {
                    ViewGroup g = (ViewGroup) v;
                    for (int i = g.getChildCount() - 1; i >= 0; i--) {
                        stack.push(g.getChildAt(i));
                    }
                }
            }
        } catch (Throwable ignored) {}
        return false;
    }

    private static void restoreForLabel(View label) {
        View container;
        synchronized (adLabelContainers) {
            container = adLabelContainers.remove(label);
            if (container != null && adLabelContainers.containsValue(container)) {
                return; // another sponsored label still holds it
            }
        }
        if (container == null) return;
        restoreGroup(container);
        restoreAdPageAlpha(container);
    }

    // test18 cold-start sweep: cached sponsored posts may already be
    // bound before hooks/discovery settle. test36: every 200ms scan
    // ONLY visible RecyclerView direct-child subtrees, total node
    // cap 1500, for 赞助内容/Sponsored text or contentDescription,
    // collapsing the sponsored row group immediately. Skips the
    // scan entirely when no RecyclerView is visible (smoothness).
    // 1.6bug12: last sweep signature per RecyclerView; when
    // nothing scrolled/changed, rescanning visible subtrees
    // every tick only burns main-thread time (flicker).
    private static final java.util.WeakHashMap<ViewGroup, String>
            lastSweepSig = new java.util.WeakHashMap<ViewGroup, String>();
    private static final java.util.WeakHashMap<ViewGroup, Long>
            lastSweepAt = new java.util.WeakHashMap<ViewGroup, Long>();
    private static final java.util.WeakHashMap<View, Long>
            reelsSkippedAt = new java.util.WeakHashMap<View, Long>();
    private static final java.util.WeakHashMap<View, Long>
            lastChildScanAt = new java.util.WeakHashMap<View, Long>();

    private static synchronized void startColdStartSweep() {
        if (coldSweepStarted) return;
        coldSweepStarted = true;
        final Handler h = new Handler(Looper.getMainLooper());
        h.postDelayed(new Runnable() {
            @Override public void run() {
                try { sweepSponsoredLabels(); }
                catch (Throwable t) { logExcThrottled("coldSweep", t); }
                // 1.6bug32: 120ms full-window scan taxed
                // scrolling; setText hook + preload watch are
                // the fast paths, sweep is the fallback.
                h.postDelayed(this, 300);
            }
        }, 300);
    }

    // 1.6bug27: single source of truth. This set had drifted
    // from adLabelKind (missing Get app, 广告· prefix), so the
    // RV sweep missed labels the setText hook would catch.
    private static String sponsoredSweepLabel(View v) {
        try {
            CharSequence[] candidates = new CharSequence[2];
            if (v instanceof TextView) candidates[0] = ((TextView) v).getText();
            candidates[1] = v.getContentDescription();
            for (CharSequence c : candidates) {
                if (c != null && adLabelKind(c) != 0)
                    return c.toString().trim();
            }
            // 1.7fix6: drift vs anyViewLabel -- Litho CTA
            // rows expose the label only via reflective
            // getText() (diag 12-24 05:08 reels scan saw
            // 立即安装 childH=121 repeatedly while the feed
            // sweep never hid the CTA row). Same cached
            // reflection, non-TextView only.
            if (!(v instanceof TextView))
                return reflectedGetTextLabel(v);
        } catch (Throwable ignored) {}
        return null;
    }

    private static void sweepSponsoredLabels() {
        try { sweepSponsoredLabelsInner(); }
        catch (Throwable ignored) {}
    }

    private static void sweepSponsoredLabelsInner() {
        // test33: never restore collapsed rows in sweep
        // (hide/restore thrash caused flashing).
        List<View> roots = windowRoots();
        java.util.List<ViewGroup> visible = new ArrayList<ViewGroup>();
        for (View root : roots) {
            if (root.getVisibility() != View.VISIBLE) continue;
            java.util.List<ViewGroup> recyclers = new ArrayList<ViewGroup>();
            findRecyclerViews(root, recyclers, new int[]{1500}); // 1.7fix45 perf
            for (ViewGroup rv : recyclers) {
                if (rv.isShown() && rv.getWidth() > 0 && rv.getHeight() > 0
                        && rv.getChildCount() > 0) {
                    visible.add(rv);
                }
            }
        }
        // 1.6bug23: Reels pager may not be reached by RV
        // discovery (nested/hidden siblings); scan visible
        // window subtree directly for ad labels.
        reelsWindowScan(roots, visible);
        if (visible.isEmpty()) return; // no feed on screen: skip scan
        for (ViewGroup rv : visible) {
            discoverBindHook(rv); // 1.7fix25 restore-only
            sweepFeedProbe(rv); // 1.7fix38 probe only
            installLithoPreDraw(rv); // 1.7fix38 anti-flash
            sweepLithoAdGroups(rv); // 1.7fix38 key grouping
            // 1.6bug12 signature skip: unchanged scroll/children
            // means the same rows were already swept; async label
            // binds are covered by the setText hook.
            try {
                View first = rv.getChildCount() > 0
                        ? rv.getChildAt(0) : null;
                // 1.6bug16: no scroll-top in signature (it
                // changed every tick while scrolling, forcing a
                // full rescan + flash); child identities change
                // when a new row enters, which is what matters.
                View last = rv.getChildCount() > 0
                        ? rv.getChildAt(rv.getChildCount() - 1) : null;
                int restored = 0;
                synchronized (collapsedContainers) {
                    for (int ci = 0; ci < rv.getChildCount(); ci++) {
                        View cc = rv.getChildAt(ci);
                        if (cc != null
                                && collapsedContainers.containsKey(cc)
                                && (cc.getVisibility() == View.VISIBLE
                                    || cc.getHeight() > 0)) restored++;
                    }
                }
                String sig = rv.getChildCount() + ":"
                        + System.identityHashCode(first) + ":"
                        + System.identityHashCode(last) + ":"
                        + rv.getHeight() + ":r" + restored;
                synchronized (lastSweepSig) {
                    // 1.6bug22: same signature forever skipped
                    // labels bound after the first scan (Reels
                    // ad at 21:05, child identities unchanged).
                    // Rescan an unchanged RV at most every 2s.
                    long nowSig = System.currentTimeMillis();
                    Long prevAt = lastSweepAt.get(rv);
                    if (sig.equals(lastSweepSig.get(rv))
                            && prevAt != null
                            && nowSig - prevAt < 2000) continue;
                    lastSweepSig.put(rv, sig);
                    lastSweepAt.put(rv, nowSig);
                }
            } catch (Throwable ignored) {}
            // test33: visible + edge direct children (viewport
            // plus an 800px peek margin each side, so a sponsored
            // header about to peek in is caught), 300-node budget
            // per child, 200ms cadence. No bind discovery, no
            // restore ever in sweep.
            int rvH = rv.getHeight();
            for (int i = 0; i < rv.getChildCount(); i++) {
                View child = rv.getChildAt(i);
                if (child == null) continue;
                boolean collapsedChild;
                synchronized (collapsedContainers) {
                    collapsedChild = collapsedContainers.containsKey(child);
                }
                if (child.getVisibility() != View.VISIBLE
                        && !collapsedChild) continue;
                if (child.getBottom() <= -800
                        || child.getTop() >= rvH + 800) {
                    continue;
                }
                // Per-child rescan throttle: same row at most
                // every 1.2s; newly entered rows scan at once
                // (sponsored header caught in the 800px margin
                // before it is visible, no pop-in flash).
                long nowMs = System.currentTimeMillis();
                boolean restoredChild;
                synchronized (collapsedContainers) {
                    restoredChild = collapsedContainers.containsKey(child)
                            && (child.getVisibility() == View.VISIBLE
                                || child.getHeight() > 0);
                }
                if (!restoredChild) {
                    synchronized (lastChildScanAt) {
                        Long prev = lastChildScanAt.get(child);
                        if (prev != null && nowMs - prev < 2000) continue; // 1.7fix45 perf
                        lastChildScanAt.put(child, nowMs);
                    }
                }
                scanChildSubtree(child, new int[]{
                        child.getHeight() >= rvH * 0.9f ? 2500 : 140});
            }
        }
    }


    private static volatile long lastReelsScanAt;
    private static volatile long lastReelsLogAt;
    private static volatile long lastReelsOffpageLogAt;
    private static final java.util.concurrent.ConcurrentHashMap<Class<?>, Object>
            getTextMethods = new java.util.concurrent.ConcurrentHashMap<Class<?>, Object>();

    private static String anyViewLabel(View v) {
        String l = sponsoredSweepLabel(v);
        if (l != null) return l;
        // Litho/custom CTA may expose getText() without being
        // a TextView (shared with adLabelString, 1.6bug24).
        // TextView getText was already read above; reflecting
        // it again per node only burns main-thread scan time.
        if (v instanceof TextView) return null;
        return reflectedGetTextLabel(v);
    }

    private static volatile String lastReelsScanSig = "";
    private static volatile long lastReelsFullScanAt;

    private static String reelsScanSig(List<View> roots,
            java.util.List<ViewGroup> visibleRvs) {
        StringBuilder b = new StringBuilder();
        for (View root : roots) {
            b.append(System.identityHashCode(root)).append(':')
             .append(root instanceof ViewGroup
                     ? ((ViewGroup) root).getChildCount() : 0)
             .append(':').append(root.getHeight()).append(';');
        }
        for (ViewGroup rv : visibleRvs) {
            View first = rv.getChildCount() > 0
                    ? rv.getChildAt(0) : null;
            View last = rv.getChildCount() > 0
                    ? rv.getChildAt(rv.getChildCount() - 1) : null;
            b.append(System.identityHashCode(rv)).append(':')
             .append(rv.getChildCount()).append(':')
             .append(System.identityHashCode(first)).append(':')
             .append(first != null ? first.getTop() : 0).append(':')
             .append(System.identityHashCode(last)).append(';');
        }
        return b.toString();
    }

    private static volatile long lastNoRvSkipAt;
    private static volatile int noRvSkipStage;

    // 1.6bug24: Reels lead-form / overlay ad (21:18 diag):
    // label 赞助内容 scanned on screen at the window bottom
    // but with no RecyclerView ancestor (rv=none childH=43),
    // so the full-screen-page branch never fired and the ad
    // stayed. Act without an RV ancestor: scroll a visible
    // full-screen RV if one exists, else close-button click
    // for a lead-form overlay, else a synthetic swipe-up on
    // the window root. Guards: label on screen in the bottom
    // quarter of a full-height window (feed sponsored headers
    // sit at a post top and always have an RV ancestor, so
    // rv=none + bottom label is a full-screen page), and no
    // feed-only RV on screen.

    // 1.6bug30: Suggested-for-you grid ad page (diag 21:47:50
    // label=赞助内容 rv=none childH=49, 21:48:00 Suggested
    // for you rv=none childH=78, no hide/skip): the sponsored
    // label sits in the page header, above the 0.6*rootH gate
    // below, and there is no RV ancestor / visible RV at all,
    // so neither the feed sweep nor the bottom-label skip
    // ever fired. The Pando layer also misses this unit (a
    // sponsored tile nested in a SUGGESTED_* wrapper, which
    // isAdUnitName treats as organic). Evidence required
    // before acting, to avoid false positives: a kind-1
    // sponsored label on screen AND (a Suggested/为你精选
    // header OR >=4 distinct image-grid tiles) in the same
    // window, with no visible RecyclerView (feed/explore
    // grids keep their RV and stay with the sweep). A normal
    // Suggested page has no sponsored label and is untouched.
    // Returns {tiles, suggested?1:0} or null when not proven.
    // 1.6bug31: evidence was recomputed (full-window
    // scan + visible-rect per tile candidate) on every
    // 120ms scan while touch/cooldown/stage-cap blocked
    // action, and once per label per scan. Cache 1s,
    // keyed by label view + text.
    private static View lastGridLabelView;
    private static String lastGridLabelText;
    private static int[] lastGridEvidence;
    private static long lastGridEvidenceAt;

    private static int[] gridAdEvidenceCached(View root, View labelView,
            String label, int rootW, int rootH) {
        long now = System.currentTimeMillis();
        if (labelView == lastGridLabelView
                && label != null && label.equals(lastGridLabelText)
                && now - lastGridEvidenceAt < 1000) {
            return lastGridEvidence;
        }
        int[] ev = gridAdEvidence(root, rootW, rootH);
        lastGridLabelView = labelView;
        lastGridLabelText = label;
        lastGridEvidence = ev;
        lastGridEvidenceAt = now;
        return ev;
    }

    private static int[] gridAdEvidence(View root, int rootW, int rootH) {
        boolean sponsored = false, suggested = false;
        java.util.HashSet<String> tileBounds =
                new java.util.HashSet<String>();
        java.util.ArrayDeque<View> stack =
                new java.util.ArrayDeque<View>();
        stack.push(root);
        int budget = 6000;
        android.graphics.Rect vr = new android.graphics.Rect();
        while (!stack.isEmpty() && budget-- > 0) {
            View v = stack.pop();
            if (v != root && v.getVisibility() != View.VISIBLE) continue;
            String label = anyViewLabel(v);
            if (label == null && v instanceof TextView) {
                CharSequence raw = ((TextView) v).getText();
                if (raw != null) label = raw.toString().trim();
            }
            if (label != null) {
                int kind = adLabelKind(label);
                if (kind == 1 && labelOnScreen(v)) sponsored = true;
                if (labelOnScreen(v) && (label.equals("为你精选")
                        || label.equalsIgnoreCase("Suggested for you")
                        || label.equalsIgnoreCase("Suggested")))
                    suggested = true;
            }
            if (v != root && !(v instanceof TextView)) {
                int w = v.getWidth(), h = v.getHeight();
                if (w >= rootW * 0.18f && w <= rootW * 0.6f
                        && h >= rootH * 0.08f && h <= rootH * 0.45f
                        && w >= h * 0.5f && w <= h * 2f
                        && v.getGlobalVisibleRect(vr) && !vr.isEmpty()) {
                    tileBounds.add(vr.left + "," + vr.top + ","
                            + vr.width() + "x" + vr.height());
                }
            }
            if (v instanceof ViewGroup) {
                ViewGroup g = (ViewGroup) v;
                for (int i = g.getChildCount() - 1; i >= 0; i--)
                    stack.push(g.getChildAt(i));
            }
        }
        if (!sponsored) return null;
        if (!suggested && tileBounds.size() < 4) return null;
        return new int[]{tileBounds.size(), suggested ? 1 : 0};
    }

    // Hide the grid-ad page container (outermost ancestor
    // below the root covering most of the window) while the
    // skip swipe runs, so the ad is not watched sliding away.
    // Alpha is restored on a timer regardless of outcome, so
    // a recycled/normal page can never stay blank.
    private static final java.util.WeakHashMap<View, Long>
            gridHideUntil = new java.util.WeakHashMap<View, Long>();

    private static void hideGridAdPage(View root, View labelView,
            int rootW, int rootH) {
        View page = null;
        View cur = labelView;
        while (cur.getParent() instanceof View) {
            cur = (View) cur.getParent();
            if (cur == root) break;
            if (cur.getWidth() >= rootW * 0.8f
                    && cur.getHeight() >= rootH * 0.5f
                    && cur.getHeight() <= rootH) {
                page = cur; // keep outermost qualifying
            }
        }
        if (page == null) return;
        final View fpage = page;
        hideAdPage(fpage);
        // 1.6bug31: timer on the (attached) root, not the
        // page (detached page queues postDelayed until
        // reattach); deadline map so a re-hide at stage 1
        // is not undone early by the stage-0 timer.
        final long until = System.currentTimeMillis() + 2600;
        synchronized (gridHideUntil) {
            gridHideUntil.put(fpage, until);
        }
        root.postDelayed(new Runnable() {
            @Override public void run() {
                synchronized (gridHideUntil) {
                    Long u = gridHideUntil.get(fpage);
                    if (u != null && u > until) return;
                    gridHideUntil.remove(fpage);
                }
                restoreAdPageAlpha(fpage);
            }
        }, 2600);
    }


    // 1.6bug37: diag 12-17 17:50 rvs=[] while a Binance
    // Reels ad label was on screen and the synthetic swipe
    // bounced back (stage0 17:50:35, stage0/1 again
    // 17:50:53/56). findRecyclerViews skips non-VISIBLE
    // subtrees and never descends into an RV, so a pager
    // under a hidden/alpha parent or nested in another RV
    // is invisible to it. Search the whole window tree
    // (any visibility, descend into RVs) for a full-screen
    // RV; prefer shown, then largest.
    private static ViewGroup findFullscreenRvAnywhere(View root,
            int rootW, int rootH) {
        // 1.6bug39: BFS + prune. Old DFS budget 6000 was
        // eaten by hidden/feed subtrees, pager never found
        // (diag viewSkipRv=0). Never descend into an RV's
        // items or a subtree shorter than the pager.
        ViewGroup best = null;
        long bestScore = -1;
        java.util.ArrayDeque<View> queue =
                new java.util.ArrayDeque<View>();
        queue.add(root);
        int budget = 4000;
        while (!queue.isEmpty() && budget-- > 0) {
            View v = queue.poll();
            boolean isRv = v != root && v instanceof ViewGroup
                    && v.getClass().getName()
                            .contains("RecyclerView");
            if (isRv && !v.getClass().getName()
                            .contains("MainFeedRecyclerView")
                    && v.getWidth() >= rootW * 0.8f
                    && v.getHeight() >= rootH * 0.65f) {
                long score = (long) v.getWidth() * v.getHeight()
                        + (v.isShown() ? (1L << 40) : 0)
                        + (((ViewGroup) v).getChildCount() > 0
                                ? (1L << 39) : 0);
                if (score > bestScore) {
                    bestScore = score;
                    best = (ViewGroup) v;
                }
            }
            if (isRv) continue; // never descend into items
            if (v instanceof ViewGroup) {
                if (v != root && v.getHeight() > 0
                        && v.getHeight() < rootH * 0.65f) continue;
                ViewGroup g = (ViewGroup) v;
                for (int i = 0; i < g.getChildCount(); i++)
                    queue.add(g.getChildAt(i));
            }
        }
        return best;
    }

    // Force a fresh scan shortly after a skip action so a
    // bounced-back ad is retried at the next stage instead
    // of waiting out the scan signature/heartbeat throttle
    // (diag stage retry took 3s).
    private static void scheduleSkipRecheck(long delayMs) {
        lastReelsScanSig = "";
        lastReelsFullScanAt = 0;
        MAIN_HANDLER.postDelayed(new Runnable() {
            @Override public void run() {
                try { sweepSponsoredLabels(); }
                catch (Throwable ignored) {}
            }
        }, delayMs);
    }

    private static int fullscreenChildDy(ViewGroup rv) {
        int dy = rv.getHeight();
        for (int i = 0; i < rv.getChildCount(); i++) {
            View c = rv.getChildAt(i);
            if (c != null && c.getHeight() >= rv.getHeight() * 0.9f
                    && Math.abs(c.getTop()) < rv.getHeight() * 0.5f
                    && c.getBottom() > 0) {
                dy = c.getBottom();
                break;
            }
        }
        return dy;
    }

    private static boolean trySkipFullscreenAd(View root, View labelView,
            String label, java.util.List<ViewGroup> visibleRvs, long now) {
        try {
            int rootH = root.getHeight(), rootW = root.getWidth();
            if (rootH <= 0 || rootW <= 0) return false;
            android.graphics.Rect r = new android.graphics.Rect();
            if (!labelView.getGlobalVisibleRect(r) || r.isEmpty()) return false;
            int[] rootLoc = new int[2];
            root.getLocationOnScreen(rootLoc);
            int labelTopInRoot = r.top - rootLoc[1];
            // 1.6bug30: header-label grid ad page (see
            // gridAdEvidence); only with no visible RV at
            // all, so feed/explore can never be swiped here.
            int[] grid = null;
            if (visibleRvs.isEmpty()) {
                // 1.6bug31: grid page may first be hit via
                // a bottom CTA label; evidence (sponsored +
                // suggested/tiles) decides, not label height.
                grid = gridAdEvidenceCached(root, labelView,
                        label, rootW, rootH);
            }
            if (labelTopInRoot < rootH * 0.6f && grid == null) {
                return false; // header label, not proven grid ad
            }
            // 1.6bug32: weak CTA alone never swipes a
            // fullscreen page (grid path above already
            // required sponsored+suggested/tiles evidence).
            if (grid == null && !isStrongAdLabel(label)) {
                return false;
            }
            ViewGroup fullscreenRv = null;
            for (ViewGroup rv : visibleRvs) {
                // 1.6bug41: MainFeedRecyclerView is 85% of
                // root height, so a feed ad label low on
                // screen was misrouted here as a Reels page
                // (diag 18:45 rv=MainFeed, jump no-pos, ad
                // neither collapsed nor skipped). Feed ads
                // belong to the collapse sweep, never pager.
                if (rv.getClass().getName()
                        .contains("MainFeedRecyclerView"))
                    continue;
                if (rv.getHeight() >= rootH * 0.8f
                        && rv.getWidth() >= rootW * 0.8f) {
                    fullscreenRv = rv;
                    break;
                }
            }
            if (fullscreenRv == null) {
                // 1.6bug37: rvs=[] in diag -- pager may be
                // under a hidden parent / nested. A hidden
                // fullscreen RV is only trusted when no
                // visible RV exists (else it could be a
                // background pager behind the feed).
                ViewGroup anywhere = findFullscreenRvAnywhere(
                        root, rootW, rootH);
                if (anywhere != null && (anywhere.isShown()
                        || visibleRvs.isEmpty())) {
                    fullscreenRv = anywhere;
                } else if (anywhere != null) {
                    // 1.6bug39: hidden-parent pager trusted
                    // when its current child verifiably
                    // carries the strong ad label (diag
                    // 18:08 pager rejected, swipe looped).
                    View cc = currentRvChild(anywhere);
                    if (cc != null
                            && subtreeHasAnyAdLabel(cc)) {
                        fullscreenRv = anywhere;
                    }
                }
            }
            // 1.6bug39: pager-API jump only. Synthetic
            // swipe never moved the pager (4 swipes, labelTop
            // frozen) and hideGridAdPage alpha-0 + 2.6s timer
            // = black screen then ad back. No pager found =
            // fail-visible: no hide, no swipe, diag why.
            if (!userGestureSettled(250)) {
                scheduleSkipRecheck(400);
                return true;
            }
            if (now - lastNoRvSkipAt < 900) return true;
            if (fullscreenRv == null) {
                // Lead-form overlay close is the only
                // non-pager action left, explicit-close only.
                View close = hasLeadFormText(root)
                        ? findCloseCandidate(root, rootW, rootH)
                        : null;
                if (close != null) {
                    lastNoRvSkipAt = now;
                    diag("adblock reels skip label=" + label
                            + " source=reels-scan-norv via=close-click"
                            + " labelTop=" + labelTopInRoot);
                    close.performClick();
                    scheduleSkipRecheck(950);
                    return true;
                }
                if (now - lastNoRvSkipAt > 5000) {
                    lastNoRvSkipAt = now;
                    StringBuilder vr = new StringBuilder();
                    for (ViewGroup rv : visibleRvs) {
                        if (vr.length() > 0) vr.append(',');
                        vr.append(rv.getClass().getSimpleName())
                          .append('x').append(rv.getChildCount())
                          .append('h').append(rv.getHeight())
                          .append(rv.isShown() ? "s" : "h");
                    }
                    diag("adblock reels skip fail-visible label="
                            + label + " labelTop=" + labelTopInRoot
                            + " rootH=" + rootH
                            + " visibleRvs=[" + vr + "]"
                            + " grid=" + (grid != null));
                }
                return true;
            }
            // Verify current page really is the ad before
            // jumping: label descendant of current child, or
            // current child subtree carries a strong label.
            View curChild = currentRvChild(fullscreenRv);
            // 1.6bug41: a true pager page fills the RV; a
            // feed row (1767/2048=86% diag) must not be
            // jumped/hidden here. Bail to collapse sweep.
            if (curChild == null
                    || curChild.getHeight()
                            < fullscreenRv.getHeight() * 0.9f) {
                return false;
            }
            boolean verified = false;
            if (curChild != null) {
                View cur = labelView;
                while (cur != null) {
                    if (cur == curChild) { verified = true; break; }
                    cur = cur.getParent() instanceof View
                            ? (View) cur.getParent() : null;
                }
                if (!verified)
                    verified = subtreeHasAnyAdLabel(curChild);
            }
            if (!verified) {
                if (now - lastNoRvSkipAt > 5000) {
                    lastNoRvSkipAt = now;
                    diag("adblock reels skip unverified label="
                            + label + " labelTop=" + labelTopInRoot
                            + " curChild="
                            + (curChild == null ? "none"
                                : curChild.getClass()
                                        .getSimpleName()));
                }
                return true;
            }
            lastNoRvSkipAt = now;
            viewSkipRv.incrementAndGet();
            diag("adblock reels skip label=" + label
                    + " source=reels-scan-norv via=pager-jump"
                    + " rv=" + fullscreenRv.getClass().getName()
                    + " shown=" + fullscreenRv.isShown()
                    + " children=" + fullscreenRv.getChildCount()
                    + " labelTop=" + labelTopInRoot
                    + " rootH=" + rootH + " " + pandoStats());
            hideAdPage(curChild);
            final ViewGroup frv = fullscreenRv;
            final View fchild = curChild;
            frv.post(new Runnable() {
                @Override public void run() {
                    jumpPagerPast(frv, fchild, true, "norv");
                }
            });
            restoreAdPageWhenPast(curChild, fullscreenRv,
                    label, 0, true);
            scheduleSkipRecheck(950);
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    private static boolean hasLeadFormText(View root) {
        java.util.ArrayDeque<View> stack = new java.util.ArrayDeque<View>();
        stack.push(root); int budget = 2000;
        while (!stack.isEmpty() && budget-- > 0) {
            View v = stack.pop();
            if (v instanceof TextView && v.isShown()) {
                CharSequence t = ((TextView) v).getText();
                if (t != null && labelOnScreen(v)) {
                    String x = t.toString();
                    if (x.contains("立即开始") || x.equals("继续")
                            || x.contains("Get started")) return true;
                }
            }
            if (v instanceof ViewGroup) {
                ViewGroup g = (ViewGroup) v;
                for (int i = g.getChildCount() - 1; i >= 0; i--)
                    stack.push(g.getChildAt(i));
            }
        }
        return false;
    }

    private static View findCloseCandidate(View root, int rootW, int rootH) {
        java.util.ArrayDeque<View> stack = new java.util.ArrayDeque<View>();
        stack.push(root);
        int budget = 3000;
        while (!stack.isEmpty() && budget-- > 0) {
            View v = stack.pop();
            if (v != root && v.getVisibility() != View.VISIBLE) continue;
            if (v.isClickable() && v.isShown()
                    && v.getWidth() > 0 && v.getWidth() <= rootW * 0.2f
                    && v.getHeight() > 0 && v.getHeight() <= rootH * 0.12f) {
                // 1.6bug31: position-only top-left candidate
                // was the back/home button (bug28 bounce);
                // 立即开始 is also a plain ad CTA, so the
                // lead-form gate alone does not prove an
                // overlay. Only click an explicit close.
                CharSequence cd = v.getContentDescription();
                String cds = cd == null ? "" : cd.toString();
                boolean closeDesc = cds.contains("关闭")
                        || cds.equalsIgnoreCase("Close")
                        || cds.equalsIgnoreCase("Dismiss");
                if (closeDesc && labelOnScreen(v)) {
                    return v;
                }
            }
            if (v instanceof ViewGroup) {
                ViewGroup g = (ViewGroup) v;
                for (int i = g.getChildCount() - 1; i >= 0; i--)
                    stack.push(g.getChildAt(i));
            }
        }
        return null;
    }

    private static void swipeUp(final View root, final int rootW,
            final int rootH) {
        // 1.6bug37: longer, slower, accelerating gesture
        // starting above the bottom CTA and left of the
        // right action rail; the old 8-step/96ms swipe at
        // x=50% was snapped back by the pager (diag
        // 17:50 stage0 then ad again 3s later).
        final float x = rootW * 0.35f;
        final float y0 = rootH * 0.72f, y1 = rootH * 0.12f;
        final long downAt = android.os.SystemClock.uptimeMillis();
        dispatchTouch(root, android.view.MotionEvent.ACTION_DOWN,
                x, y0, downAt, downAt);
        final int steps = 18;
        for (int i = 1; i <= steps; i++) {
            final int step = i;
            root.postDelayed(new Runnable() {
                @Override public void run() {
                    float f = (float) Math.pow(
                            (double) step / steps, 1.15);
                    float y = y0 + (y1 - y0) * f;
                    long t = android.os.SystemClock.uptimeMillis();
                    dispatchTouch(root,
                            step == steps
                                    ? android.view.MotionEvent.ACTION_UP
                                    : android.view.MotionEvent.ACTION_MOVE,
                            x, y, downAt, t);
                }
            }, i * 16L);
        }
    }

    private static void dispatchTouch(View root, int action, float x,
            float y, long downAt, long eventAt) {
        android.view.MotionEvent ev = android.view.MotionEvent.obtain(
                downAt, eventAt, action, x, y, 0);
        try { root.dispatchTouchEvent(ev); }
        catch (Throwable ignored) {}
        ev.recycle();
    }

    private static void reelsWindowScan(List<View> roots,
            java.util.List<ViewGroup> visibleRvs) {
        // 1.7fix45 perf: pure main-feed screen is handled by
        // the RV sweep + key pre-draw; the full-window label
        // scan (3000-node budget, reflective getText per
        // node) every 300ms was the biggest remaining
        // main-thread tax while scrolling the feed. Scan
        // only when a non-feed RV is visible or no RV at
        // all (grid/overlay ad pages keep their path).
        if (!visibleRvs.isEmpty()) {
            boolean onlyFeed = true;
            for (ViewGroup rv : visibleRvs) {
                if (!rv.getClass().getName().contains("MainFeed")) {
                    onlyFeed = false;
                    break;
                }
            }
            if (onlyFeed) return;
        }
        long now = System.currentTimeMillis();
        // 1.6bug25: 900ms throttle made the skip land ~1-3s
        // after the ad page was already on screen (diag
        // 21:21:50 swipe, 21:21:53 close). Sweep cadence is
        // 300ms; scan every sweep.
        if (now - lastReelsScanAt < 300) return; // 1.6bug32 was 120
        // 1.6bug32: unchanged window signature + recent full
        // scan = skip; async label binds arrive via setText.
        // Forced rescan at least every 1s regardless.
        String sig = reelsScanSig(roots, visibleRvs);
        if (sig.equals(lastReelsScanSig)
                && now - lastReelsFullScanAt < 1000) {
            lastReelsScanAt = now;
            return;
        }
        lastReelsScanSig = sig;
        lastReelsFullScanAt = now;
        lastReelsScanAt = now;
        int nodes = 0;
        StringBuilder rvInfo = new StringBuilder();
        for (ViewGroup rv : visibleRvs) {
            if (rvInfo.length() > 0) rvInfo.append(',');
            String n = rv.getClass().getName();
            rvInfo.append(n.substring(n.lastIndexOf('.') + 1))
                  .append('x').append(rv.getChildCount())
                  .append('h').append(rv.getHeight());
        }
        for (View root : roots) {
            if (root.getVisibility() != View.VISIBLE) continue;
            java.util.ArrayDeque<View> stack = new java.util.ArrayDeque<View>();
            stack.push(root);
            int budget = 3000; // 1.6bug32 was 6000
            while (!stack.isEmpty() && budget-- > 0) {
                View v = stack.pop();
                if (v != root && v.getVisibility() != View.VISIBLE) continue;
                nodes++;
                String label = anyViewLabel(v);
                if (label != null) {
                    // Only act when inside a full-screen RV page
                    // (Reels); feed rows handled by RV sweep.
                    View child = v; ViewGroup rv = null;
                    View cur = v;
                    while (cur.getParent() instanceof View) {
                        View par = (View) cur.getParent();
                        if (par.getClass().getName().contains("RecyclerView")
                                && par instanceof ViewGroup) {
                            rv = (ViewGroup) par; child = cur; break;
                        }
                        cur = par;
                    }
                    if (rv != null && rv.getHeight() > 0
                            && child.getHeight() >= rv.getHeight() * 0.9f
                            && isCurrentReelsPage(child, rv)
                            && labelOnScreen(v)) {
                        diag("adblock reels scan hit label=" + label
                                + " rv=" + rv.getClass().getName()
                                + " childH=" + child.getHeight()
                                + " childTop=" + child.getTop()
                                + " rvH=" + rv.getHeight());
                        collapseForLabel(v, label, 0, "reels-scan");
                        return;
                    } else if (rv != null && rv.getHeight() > 0
                            && child.getHeight() >= rv.getHeight() * 0.9f
                            && adLabelKind(label) <= 2) {
                        // 1.6bug31: kind-3 Suggested preloaded
                        // page is normal; watching it alpha-
                        // hid and auto-skipped suggested reels.
                        // 1.6bug24: full-screen page but not the
                        // current one (preloaded prev/next), or
                        // its label is off-screen. Log throttled
                        // and keep scanning: the current page's
                        // label may still be ahead in the tree,
                        // and this page is re-hit when swiped to.
                        if (now - lastReelsOffpageLogAt > 5000) {
                            lastReelsOffpageLogAt = now;
                            diag("adblock reels label-offpage label="
                                    + label + " source=reels-scan"
                                    + " childTop=" + child.getTop()
                                    + " rvH=" + rv.getHeight()
                                    + " labelOnScreen=" + labelOnScreen(v));
                        }
                        // 1.7fix9: tall feed row, not a preloaded
                        // page: group-collapse it here.
                        if (isMainFeedRv(rv)) {
                            collapseForLabel(v, label, 0, "feed-scan");
                            return;
                        }
                        // 1.6bug32: weak CTA on a preloaded
                        // normal page must not alpha-hide/skip it.
                        if (isStrongAdLabel(label))
                            watchPreloadedAdPage(child, rv, label);
                    } else if (trySkipFullscreenAd(root, v, label,
                            visibleRvs, now)) {
                        // 1.6bug24: label in a full-screen
                        // window without an RV ancestor
                        // (rv=none): skipped/closed directly.
                        return;
                    } else if (now - lastReelsLogAt > 5000) {
                        lastReelsLogAt = now;
                        diag("adblock reels scan label-no-fullscreen label="
                                + label + " rv="
                                + (rv == null ? "none" : rv.getClass().getName())
                                + " childH=" + child.getHeight());
                    }
                }
                if (v instanceof ViewGroup) {
                    ViewGroup g = (ViewGroup) v;
                    for (int i = g.getChildCount() - 1; i >= 0; i--)
                        stack.push(g.getChildAt(i));
                }
            }
        }
        // 1.6bug29: no ad label this scan -> next ad page
        // gets a fresh fallback budget. 1.6bug31: not
        // during the swipe animation (label flickers out
        // for a scan, resetting the cap -> endless swipe
        // loop fighting the pager, cf. diag stage 0-13).
        if (now - lastNoRvSkipAt > 3000) noRvSkipStage = 0;
        // 1.6bug32: heartbeat diag 5s -> 30s (file write
        // churn), carrying pando counters so one diag line
        // proves whether the data layer ever fires.
        if (now - lastReelsLogAt > 30000) {
            lastReelsLogAt = now;
            diag("adblock reels scan nodes=" + nodes
                    + " rvs=[" + rvInfo + "] no-label "
                    + pandoStats());
            if (PROBE_MODE) probeCurrentMediaAdFields();
        }
    }

    private static void findRecyclerViews(View root,
            java.util.List<ViewGroup> out, int[] budget) {
        java.util.ArrayDeque<View> stack = new java.util.ArrayDeque<View>();
        stack.push(root);
        while (!stack.isEmpty() && budget[0] > 0) {
            View v = stack.pop();
            budget[0]--;
            // 1.6bug23: hidden feed fragment subtree ate the
            // whole budget before Reels pager was reached
            // (diag 21:08 sweep only MainFeedRecyclerView).
            if (v != root && v.getVisibility() != View.VISIBLE) continue;
            if (v.getClass().getName().contains("RecyclerView")) {
                if (v instanceof ViewGroup) out.add((ViewGroup) v);
                continue; // never descend into feed items here
            }
            if (v instanceof ViewGroup) {
                ViewGroup g = (ViewGroup) v;
                for (int i = g.getChildCount() - 1; i >= 0; i--) {
                    stack.push(g.getChildAt(i));
                }
            }
        }
    }

    // 1.7fix6: CTA/actions/caption rows can bind AFTER the
    // sponsored header+media group already collapsed (diag
    // 12-24 05:08 hide rows=2 heights=[143,1080], then the
    // 立即安装 CTA row + actions + caption stayed visible).
    // Extend the group over a late-bound tail: first row
    // must carry a strong CTA (proof it belongs to the ad),
    // then up to 3 short rows, stopping at story/next-post
    // header/tall media. No strong CTA = no extension, so
    // a normal post below a collapsed ad is never eaten.
    // 1.7fix13: actions row = short row whose visible
    // texts are only counts (246 / 5) or action content
    // descriptions; a header/caption row carries a
    // username or sentence and never qualifies.
    private static boolean isActionsRow(View row) {
        try {
            if (row.getHeight() <= 0 || row.getHeight() > 400)
                return false;
            java.util.ArrayDeque<View> stack =
                    new java.util.ArrayDeque<View>();
            stack.push(row);
            int budget = 200;
            boolean sawCount = false;
            boolean sawActionCd = false;
            while (!stack.isEmpty() && budget-- > 0) {
                View v = stack.pop();
                CharSequence cd = v.getContentDescription();
                if (cd != null) {
                    String t = cd.toString().trim();
                    if (t.equals("赞") || t.equals("喜欢")
                            || t.equals("评论") || t.equals("分享")
                            || t.equals("收藏") || t.equals("转发")
                            || t.equalsIgnoreCase("Like")
                            || t.equalsIgnoreCase("Comment")
                            || t.equalsIgnoreCase("Share")
                            || t.equalsIgnoreCase("Save")
                            || t.equalsIgnoreCase("Repost"))
                        sawActionCd = true;
                }
                if (v instanceof TextView) {
                    CharSequence cs = ((TextView) v).getText();
                    if (cs != null) {
                        String t = cs.toString().trim();
                        if (!t.isEmpty()) {
                            if (t.matches("[0-9][0-9,.]*[KkMm万亿]?"))
                                sawCount = true;
                            else return false;
                        }
                    }
                }
                String rt = reflectedText(v);
                if (rt != null && !rt.isEmpty()) {
                    if (rt.matches("[0-9][0-9,.]*[KkMm万亿]?"))
                        sawCount = true;
                    else return false;
                }
                if (v instanceof ViewGroup) {
                    ViewGroup g = (ViewGroup) v;
                    for (int i = g.getChildCount() - 1; i >= 0; i--)
                        stack.push(g.getChildAt(i));
                }
            }
            return sawCount || sawActionCd;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static final java.util.WeakHashMap<java.util.List<View>, Boolean>
            tailProbeLogged =
            new java.util.WeakHashMap<java.util.List<View>, Boolean>();

    // 1.7fix13 probe: short row after a collapsed ad
    // group that we refused to extend over (evidence
    // insufficient). Log its texts once per group so
    // the next diag proves what the tail actually is.
    private static void probeTailRow(java.util.List<View> grp,
            View sib, boolean provenAd, boolean mediaCollapsed) {
        try {
            if (sib.getHeight() <= 0 || sib.getHeight() > 400)
                return;
            synchronized (tailProbeLogged) {
                if (tailProbeLogged.containsKey(grp)) return;
                tailProbeLogged.put(grp, Boolean.TRUE);
            }
            StringBuilder texts = new StringBuilder();
            java.util.ArrayDeque<View> stack =
                    new java.util.ArrayDeque<View>();
            stack.push(sib);
            int budget = 120;
            while (!stack.isEmpty() && budget-- > 0
                    && texts.length() < 200) {
                View v = stack.pop();
                CharSequence cs = null;
                if (v instanceof TextView)
                    cs = ((TextView) v).getText();
                if (cs == null) cs = v.getContentDescription();
                if (cs != null) {
                    String t = cs.toString().trim();
                    if (!t.isEmpty()) {
                        if (texts.length() > 0) texts.append('|');
                        texts.append(t.length() > 40
                                ? t.substring(0, 40) : t);
                    }
                }
                if (v instanceof ViewGroup) {
                    ViewGroup g = (ViewGroup) v;
                    for (int i = g.getChildCount() - 1; i >= 0; i--)
                        stack.push(g.getChildAt(i));
                }
            }
            diag("adblock tail-probe ver=1.7fix45 proven=" + provenAd
                    + " media=" + mediaCollapsed
                    + " actions=" + isActionsRow(sib) + " h="
                    + sib.getHeight() + " texts=[" + texts + "]");
        } catch (Throwable ignored) {}
    }

    private static void extendCollapsedTail(View child,
            java.util.List<View> grp) {
        try {
            if (grp == null || grp.isEmpty()) return;
            // 1.7fix25 SAFE MODE: tail-extend and orphan
            // recovery DISABLED, probe only. Adjacency /
            // span / actions-first evidence kept eating
            // normal header/media rows (fix23 diag
            // tail-extend [121,286], spaceeves/sogi_wang/
            // swissmici eaten). Never collapse here.
            synchronized (orphanProbeLogged) {
                if (!orphanProbeLogged.containsKey(grp)) {
                    orphanProbeLogged.put(grp, Boolean.TRUE);
                    diag("adblock safe-probe ver=1.7fix45"
                            + " grpRows=" + grp.size()
                            + " tail-extend=off orphan=off");
                }
            }
            if (grp.size() >= 0) return; // safe mode
            // 1.7fix16: anchor = last group row ONLY,
            // and it must still be collapse-registered.
            // fix15 anchored on the highest-index attached
            // group row: recycled group rows reattach inside
            // normal posts, so extend ran from inside a
            // normal post. Detached/unregistered anchor =
            // fail open, never extend.
            View last = grp.get(grp.size() - 1);
            synchronized (collapsedContainers) {
                if (!collapsedContainers.containsKey(last))
                    return;
            }
            if (!(last.getParent() instanceof ViewGroup)
                    || !last.getParent().getClass().getName()
                            .contains("RecyclerView")) return;
            ViewGroup rv = (ViewGroup) last.getParent();
            int idx = rv.indexOfChild(last);
            if (idx < 0) return;
            // 1.7fix13: diag 12-24 05:49 hide rows=2
            // [143,1080] / rows=1 [1920] left actions+
            // caption visible: tail rows bind after the
            // group collapsed and carry no CTA (Wanlihui
            // ad), so the CTA-first rule never extended.
            // A proven ad group (kind-1/feedback label in
            // a collapsed row + collapsed tall media) may
            // extend over an actions-first tail: actions
            // row (counts/icons only) cannot be a post
            // header, and rows after it up to the next
            // header/story/tall row are this ad's caption/
            // date. No actions/CTA first row = no extend
            // (next post header is never eaten), probe-log
            // the row once per group instead.
            boolean provenAd;
            synchronized (collapsedGroups) {
                provenAd = provenGroups.containsKey(grp);
            }
            boolean mediaCollapsed = false;
            for (View r : grp) {
                if (subtreeHasAdKind(r, 1)) provenAd = true;
                synchronized (collapsedContainers) {
                    CollapsedState st = collapsedContainers.get(r);
                    if (st != null && (st.height > 400
                            || st.measuredHeight > 400))
                        mediaCollapsed = true;
                }
                if (r.getHeight() > 400) mediaCollapsed = true;
            }
            // 1.7fix19: orphan ad media (Zen 12-24 06:24
            // two headless media rows stacked, tap opens
            // ad landing page). Diag 06:23:33 hide rows=4
            // [143,0,0,338]: media row was 0-height /
            // unmeasured at collapse, bound later as a
            // tall row INSIDE the group span (between
            // collapsed header and caption), never after
            // the group end where tail-extend looks.
            // Adjacency + 0-height placeholder does NOT
            // distinguish: the 06:03 mis-eat group was
            // [143,0,0,286], identical structure, and the
            // adjacent tall row was normal media. The
            // distinguishing evidence is adapter position:
            // the ad's own media row carries a position
            // strictly inside the proven group's position
            // span; the next normal post's media position
            // is after the whole span. Gate: proven group
            // + a group row collapsed at measuredHeight 0
            // (placeholder) + tall row between first/last
            // group child index + its adapter position
            // inside the group span + next row is a
            // collapsed group row / actions / next header.
            // Any element missing = probe, never collapse.
            if (provenAd) {
                boolean zeroPlaceholder = false;
                int firstIdx = Integer.MAX_VALUE, lastIdx = -1;
                int minPos = Integer.MAX_VALUE, maxPos = -1;
                for (View r : grp) {
                    synchronized (collapsedContainers) {
                        CollapsedState st =
                                collapsedContainers.get(r);
                        if (st != null && st.measuredHeight == 0)
                            zeroPlaceholder = true;
                    }
                    if (r.getParent() == rv) {
                        int ri = rv.indexOfChild(r);
                        if (ri >= 0) {
                            firstIdx = Math.min(firstIdx, ri);
                            lastIdx = Math.max(lastIdx, ri);
                            int rp = childAdapterPos(rv, r);
                            if (rp >= 0) {
                                minPos = Math.min(minPos, rp);
                                maxPos = Math.max(maxPos, rp);
                            }
                        }
                    }
                }
                if (lastIdx > firstIdx) {
                    for (int j = firstIdx + 1; j < lastIdx; j++) {
                        View sib = rv.getChildAt(j);
                        if (sib == null || sib.getHeight() <= 400)
                            continue;
                        synchronized (collapsedContainers) {
                            if (collapsedContainers
                                    .containsKey(sib)) continue;
                        }
                        int sp = childAdapterPos(rv, sib);
                        View after = j + 1 < rv.getChildCount()
                                ? rv.getChildAt(j + 1) : null;
                        boolean afterOk = after == null
                                || grp.contains(after)
                                || isActionsRow(after)
                                || isNextPostHeader(after)
                                || isStoryRow(after);
                        // 1.7fix25: splice root cause was
                        // tail-extend eating a header row
                        // (diag fix18 06:26:50 [338,143]),
                        // not this span gate (fix19 was not
                        // installed). Span gate retained;
                        // header markers now recognised by
                        // isNextPostHeader above.
                        // 1.7fix25: Litho rows often have
                        // adapter pos -1 (1.6bug41), making
                        // the span test silently never pass
                        // and never probe (diag 06:41 no
                        // orphan-probe). Child index strictly
                        // between collapsed group rows is the
                        // same ordering evidence; a tall row
                        // AFTER the group end is still never
                        // taken (fix16 mis-eat).
                        boolean posInside = sp > minPos
                                && sp < maxPos;
                        boolean posUnknown = sp < 0
                                || maxPos <= minPos;
                        // 1.7fix25: childspan fallback
                        // REVERTED. posUnknown (Litho pos -1,
                        // the common case) + child index
                        // between recycled group rows is not
                        // proof; normal media sits there too.
                        // Strict adapter-pos-inside only;
                        // otherwise probe, never collapse.
                        // 1.7fix25: orphan-media collapse
                        // DISABLED, probe only. Group rows
                        // recycle; their adapter positions
                        // can bracket a normal post's media
                        // pos, so posInside is not proof
                        // either (normal media eaten,
                        // Zen 12-24 17:38, no orphan-hide
                        // in diag but no other fix22 path
                        // accounts for it). Leak an orphan
                        // ad over eating normal media.
                        if (false && zeroPlaceholder && afterOk
                                && posInside
                                && !isNextPostHeader(sib)
                                && !isStoryRow(sib)) {
                            collapseRow(sib);
                            grp.add(sib);
                            rv.requestLayout();
                            diag("adblock orphan-media hide"
                                    + " ver=1.7fix45 h="
                                    + sib.getHeight() + " pos="
                                    + sp + " span=[" + minPos
                                    + "," + maxPos + "] idx=" + j
                                    + " grpIdx=[" + firstIdx
                                    + "," + lastIdx + "] via="
                                    + (posInside ? "pos"
                                            : "childspan"));
                        } else {
                            synchronized (orphanProbeLogged) {
                                if (!orphanProbeLogged
                                        .containsKey(grp)) {
                                    orphanProbeLogged.put(grp,
                                            Boolean.TRUE);
                                    diag("adblock orphan-probe"
                                            + " ver=1.7fix45 h="
                                            + sib.getHeight()
                                            + " pos=" + sp
                                            + " span=[" + minPos
                                            + "," + maxPos + "]"
                                            + " zero="
                                            + zeroPlaceholder
                                            + " afterOk="
                                            + afterOk
                                            + " idx=" + j
                                            + " grpIdx=[" + firstIdx
                                            + "," + lastIdx + "]");
                                }
                            }
                        }
                    }
                }
            }
            java.util.List<View> tail = new ArrayList<View>();
            int shortTail = 0;
            boolean sawCta = false;
            for (int j = idx + 1;
                    j < rv.getChildCount() && tail.size() < 5; j++) {
                View sib = rv.getChildAt(j);
                if (sib == null || isStoryRow(sib)
                        || isNextPostHeader(sib)) break;
                synchronized (collapsedContainers) {
                    if (collapsedContainers.containsKey(sib))
                        continue;
                }
                // 1.7fix25: weak CTA （联系我们） counts
                // as tail CTA only in a proven group with
                // collapsed media; alone it proves nothing.
                boolean cta = subtreeHasStrongCta(sib)
                        || (provenAd && mediaCollapsed
                            && subtreeHasAnyCta(sib));
                // 1.7fix14: header collapsed before the
                // media row bound/measured (initial group
                // stopped at the unmeasured row), then the
                // tall media binds right after the group
                // with no header/actions of its own --
                // headless ad media left between posts
                // (Zen 12-24 05:55 Xingyun VPN screenshot).
                // A proven ad group with NO collapsed
                // media yet may take exactly one directly
                // adjacent tall row as its media: RV child
                // order puts the ad media next, a normal
                // post would interpose its header row
                // (isNextPostHeader above). Media already
                // collapsed = tall row is the next post,
                // never take it. Orphan tall row with no
                // proven group is never guessed at.
                if (tail.isEmpty() && sib.getHeight() > 400) {
                    // 1.7fix16: fix14 header-only media take
                    // also REVERTED, same evidence: diag
                    // 06:03:08 hide rows=4 [143,0,0,286]
                    // (no collapsed media) then tail-extend
                    // [1080] ate normal media, tail-probe =
                    // that post's actions. Single-row normal
                    // posts interpose NO header row, so an
                    // adjacent tall row is never proof.
                    // 1.7fix16: orphan-media take REVERTED.
                    // Diag 12-24 06:02-06:03: complete ad
                    // hide rows=5, then tail-extend [1920] /
                    // [1080] ate the next NORMAL post media,
                    // tail-probe showing that post's actions
                    // (288/17h, 18.5w/10-3). A single-row
                    // normal post (header overlaid on media)
                    // has no separate header row and actions
                    // right below -- indistinguishable from
                    // headless ad media by adjacency. Adjacency
                    // is not proof; a leaked orphan ad is
                    // acceptable, eaten normal media is not.
                    // 1.7fix25: probe once per proven group
                    // so diag proves whether the adjacent
                    // tall row is orphan media or next post.
                    if (provenAd) {
                        synchronized (orphanProbeLogged) {
                            if (!orphanProbeLogged
                                    .containsKey(grp)) {
                                orphanProbeLogged.put(grp,
                                        Boolean.TRUE);
                                diag("adblock orphan-probe"
                                        + " ver=1.7fix45 adjacent"
                                        + " h=" + sib.getHeight()
                                        + " pos="
                                        + childAdapterPos(rv, sib)
                                        + " mediaCollapsed="
                                        + mediaCollapsed
                                        + " grpRows="
                                        + grp.size());
                            }
                        }
                    }
                    break;
                }
                if (tail.isEmpty() && !cta) {
                    if (!(provenAd && mediaCollapsed
                            && (isActionsRow(sib)
                                || isLongCaptionRow(sib)))) {
                        probeTailRow(grp, sib, provenAd, mediaCollapsed);
                        break;
                    }
                }
                // 1.7fix18: long caption after the ad
                // actions row (height >400) is this ad's
                // tail, not next post media.
                // 1.7fix25: long caption may be the FIRST
                // tail row (actions already collapsed in
                // the group, Vantix caption left visible);
                // fix18 required !tail.isEmpty() here while
                // the first-row check above allowed it, so
                // height>400 broke the loop anyway.
                boolean longCaption = !cta && provenAd
                        && mediaCollapsed
                        && isLongCaptionRow(sib);
                if (!cta && !longCaption
                        && (sib.getHeight() <= 0
                        || sib.getHeight() > 400)) break;
                // 1.7fix16: non-CTA tail cap. Actions+
                // caption/date is at most 2 short rows
                // (often 1 combined row, diag h=265/275/
                // 286); a 3rd short row is the next post
                // header (ordinary headers carry no
                // rotating subtitle, isNextPostHeader
                // misses them). Eating it left normal
                // media headless. CTA tails keep 5.
                if (cta) sawCta = true;
                if (!sawCta && sib.getHeight() <= 400) {
                    if (shortTail >= 2) break;
                    shortTail++;
                }
                tail.add(sib);
            }
            if (tail.isEmpty()) return;
            StringBuilder heights = new StringBuilder();
            for (View row : tail) {
                if (heights.length() > 0) heights.append(',');
                heights.append(row.getHeight());
                collapseRow(row);
                grp.add(row);
            }
            rv.requestLayout();
            diag("adblock tail-extend rows=" + tail.size()
                    + " heights=[" + heights + "]");
        } catch (Throwable ignored) {}
    }

    private static boolean subtreeHasAdLabel(View root) {
        java.util.ArrayDeque<View> stack = new java.util.ArrayDeque<View>();
        stack.push(root);
        int budget = 200;
        while (!stack.isEmpty() && budget-- > 0) {
            View v = stack.pop();
            if (sponsoredSweepLabel(v) != null) return true;
            if (v instanceof ViewGroup) {
                ViewGroup g = (ViewGroup) v;
                for (int i = g.getChildCount() - 1; i >= 0; i--)
                    stack.push(g.getChildAt(i));
            }
        }
        return false;
    }

    private static void scanChildSubtree(View child, int[] budget) {
        if (child == null) return;
        synchronized (collapsedContainers) {
            if (collapsedContainers.containsKey(child)) {
                // 1.7fix38 sweep-layer restore: bind hook
                // missed this adapter in fix25 (diag: no
                // recycle-restore), so a collapsed row with
                // normal-header evidence (avatar/more-
                // actions cd) and no ad label is restored
                // here. An ad header with Litho-cleared
                // label looks identical; restoring an ad
                // header beats eating a normal post.
                // Sweep re-collapses if label reappears.
                try {
                    if (isNextPostHeader(child)
                            && !subtreeHasAdLabel(child)) {
                        diag("adblock sweep recycle-restore"
                                + " ver=1.7fix45 h="
                                + child.getHeight());
                        restoreGroup(child);
                        synchronized (collapsedContainers) {
                            if (collapsedContainers.containsKey(child)) {
                                java.util.List<View> self =
                                        new ArrayList<View>();
                                self.add(child);
                                synchronized (collapsedGroups) {
                                    collapsedGroups.put(child, self);
                                }
                                restoreGroup(child);
                            }
                        }
                        return;
                    }
                } catch (Throwable ignored) {}
                // Restored by layout after a 0-height collapse:
                // re-collapse it and its group siblings.
                if (child.getVisibility() == View.VISIBLE
                        || child.getHeight() > 0) {
                    java.util.List<View> grp = null;
                    synchronized (collapsedGroups) {
                        grp = collapsedGroups.get(child);
                        if (grp == null) {
                            for (java.util.List<View> g
                                    : collapsedGroups.values()) {
                                if (g != null && g.contains(child)) {
                                    grp = g; break;
                                }
                            }
                        }
                    }
                    if (grp != null) {
                        for (View r : grp) collapseRow(r);
                        extendCollapsedTail(child, grp);
                    } else {
                        collapseRow(child);
                    }
                    if (child.getParent() instanceof View) {
                        ((View) child.getParent()).requestLayout();
                    }
                    // 1.7fix45: diag broadcast per re-collapse
                    // churned the main thread during scroll.
                    if ((++reCollapseLogCount) <= 5
                            || reCollapseLogCount % 50 == 0)
                        diag("adblock re-collapse restored row h="
                                + child.getHeight());
                } else {
                    // 1.7fix13: tail rows bind after the
                    // group collapsed and nothing restores
                    // it, so extension must run on plain
                    // rescans too (diag 05:49 actions+
                    // caption left visible). Cheap: group
                    // lookup + first following row only
                    // until a tail actually binds.
                    java.util.List<View> grp = null;
                    synchronized (collapsedGroups) {
                        grp = collapsedGroups.get(child);
                        if (grp == null) {
                            for (java.util.List<View> g
                                    : collapsedGroups.values()) {
                                if (g != null && g.contains(child)) {
                                    grp = g; break;
                                }
                            }
                        }
                    }
                    if (grp != null)
                        extendCollapsedTail(child, grp);
                }
                return;
            }
        }
        java.util.ArrayDeque<View> stack = new java.util.ArrayDeque<View>();
        stack.push(child);
        View threadsJoinedLabel = null;
        String threadsJoinedText = null;
        boolean threadsHeader = false;
        View pymkLabel = null;
        boolean pymkCompanion = false;
        // 1.7fix10: suggested-USERS card (Zen 2026-12-24
        // 这种不能放): title row exact 为你推荐 + 查看全部
        // in the SAME row. A suggested POST header has
        // 为你推荐 as subtitle but no 查看全部, so it never
        // triggers; collapse additionally requires follow-
        // button card evidence (below), never the title
        // alone. Deliberately NOT in adLabelKind, so
        // setText/bind paths cannot hide suggested posts.
        boolean sugUsersTitle = false;
        boolean sugUsersSeeAll = false;
        boolean sugUsersFollow = false;
        while (!stack.isEmpty() && budget[0] > 0) {
            View v = stack.pop();
            budget[0]--;
            String label = sponsoredSweepLabel(v);
            if (label != null) {
                // 1.6bug32: weak CTA is not proof and must not
                // end the scan before a sponsored/strong label
                // later in the same row is seen.
                if (adLabelKind(label) == 2
                        && !isStrongAdLabel(label)) {
                    // keep scanning
                } else {
                    try { collapseForLabel(v, label, 0, "sweep"); }
                    catch (Throwable ignored) {}
                    return; // one sponsored label per post
                }
            }
            // 1.7fix45 perf: exact-text sources read once
            // per node (was up to 7 viewHasExactText calls,
            // each re-reading text/cd + reflective getText).
            java.util.HashSet<String> exact =
                    new java.util.HashSet<String>();
            try {
                if (v instanceof TextView) {
                    CharSequence t = ((TextView) v).getText();
                    if (t != null) exact.add(t.toString().trim());
                }
                CharSequence cd = v.getContentDescription();
                if (cd != null) exact.add(cd.toString().trim());
                String rt = reflectedText(v);
                if (rt != null) exact.add(rt);
            } catch (Throwable ignored) {}
            // 1.7fix9: 为你推荐 suggested posts show normally
            // (test36/fix7 blocking removed per Zen).
            if (exact.contains("Threads")) {
                threadsHeader = true;
            } else if (threadsJoinedLabel == null) {
                String jt = null;
                if (v instanceof TextView) {
                    CharSequence t = ((TextView) v).getText();
                    if (t != null) jt = t.toString().trim();
                }
                if (jt != null && isThreadsJoinedLabel(jt)) {
                    threadsJoinedLabel = v;
                    threadsJoinedText = jt;
                }
            }
            if (threadsHeader && threadsJoinedLabel != null) {
                try {
                    collapseForLabel(threadsJoinedLabel,
                            threadsJoinedText, 0, "sweep");
                } catch (Throwable ignored) {}
                return;
            }
            // 1.7fix8: facebook PYMK card combo in one row.
            if (exact.contains("可能认识")) {
                if (pymkLabel == null) pymkLabel = v;
            } else if (exact.contains("打开应用")
                    || exact.contains("查看主页")
                    || exact.contains("推荐用户")) {
                pymkCompanion = true;
            }
            if (pymkLabel != null && pymkCompanion) {
                try {
                    collapseForLabel(pymkLabel, "可能认识", 0, "sweep");
                } catch (Throwable ignored) {}
                return;
            }
            if (exact.contains("为你推荐")
                    || exact.contains("Suggested for you")) {
                sugUsersTitle = true;
            } else if (exact.contains("查看全部")
                    || exact.contains("See all")) {
                sugUsersSeeAll = true;
            } else if (exact.contains("关注")
                    || exact.contains("Follow")) {
                sugUsersFollow = true;
            }
            if (v instanceof ViewGroup) {
                ViewGroup g = (ViewGroup) v;
                for (int i = g.getChildCount() - 1; i >= 0; i--) {
                    stack.push(g.getChildAt(i));
                }
            }
        }
        // 1.7fix10: collapse the suggested-users unit only
        // with card evidence: follow button in this row, or
        // the next RV row is a user-card row (关注 + 为你推荐
        // exact, not a post header). Title alone = no-op.
        if (sugUsersTitle && sugUsersSeeAll) {
            try {
                java.util.List<View> rows =
                        new ArrayList<View>();
                rows.add(child);
                boolean cardEvidence = sugUsersFollow;
                if (!cardEvidence
                        && child.getParent() instanceof ViewGroup
                        && child.getParent().getClass().getName()
                                .contains("RecyclerView")) {
                    ViewGroup rv = (ViewGroup) child.getParent();
                    int idx = rv.indexOfChild(child);
                    if (idx >= 0 && idx + 1 < rv.getChildCount()) {
                        View sib = rv.getChildAt(idx + 1);
                        if (sib != null && !isStoryRow(sib)
                                && !isNextPostHeader(sib)
                                && (subtreeHasExactText(sib, "关注")
                                    || subtreeHasExactText(sib, "Follow"))
                                && (subtreeHasExactText(sib, "为你推荐")
                                    || subtreeHasExactText(sib,
                                            "Suggested for you"))) {
                            rows.add(sib);
                            cardEvidence = true;
                        }
                    }
                }
                if (cardEvidence) {
                    StringBuilder heights = new StringBuilder();
                    boolean anyNew = false;
                    for (View row : rows) {
                        if (heights.length() > 0) heights.append(',');
                        heights.append(row.getHeight());
                        if (collapseRow(row)) anyNew = true;
                    }
                    synchronized (collapsedGroups) {
                        collapsedGroups.put(child, rows);
                    }
                    if (anyNew) {
                        if (child.getParent() instanceof View) {
                            ((View) child.getParent())
                                    .requestLayout();
                        }
                        adViewHidden++;
                        diag("adblock view-label hide #"
                                + adViewHidden
                                + " label=为你推荐用户卡 source=sweep"
                                + " rows=" + rows.size()
                                + " heights=[" + heights + "]");
                    }
                }
            } catch (Throwable ignored) {}
        }
    }

    private static List<View> windowRoots() {
        List<View> roots = new ArrayList<View>();
        try {
            Class<?> wmg = Class.forName("android.view.WindowManagerGlobal");
            Object inst = XposedHelpers.callStaticMethod(wmg, "getInstance");
            java.lang.reflect.Field vf = wmg.getDeclaredField("mViews");
            vf.setAccessible(true);
            Object views = vf.get(inst);
            if (views instanceof List) {
                for (Object v : (List<?>) views) if (v instanceof View) roots.add((View) v);
            } else if (views instanceof Object[]) {
                for (Object v : (Object[]) views) if (v instanceof View) roots.add((View) v);
            }
        } catch (Throwable t) {
            logExcThrottled("window roots", t);
        }
        if (roots.isEmpty() && lastActivity != null && lastActivity.getWindow() != null) {
            roots.add(lastActivity.getWindow().getDecorView());
        }
        return roots;
    }

    private static String mediaId(Object media) {
        try {
            if (mediaIdMethod != null && media != null) {
                Object v = mediaIdMethod.invoke(media);
                if (v instanceof String) {
                    String s = (String) v;
                    return s.length() > 24 ? s.substring(0, 24) : s;
                }
            }
            if (media != null) {
                String s = ThreadsVideoSave.treeString(media, "id");
                if (s == null) s = ThreadsVideoSave.treeString(media, "code");
                if (s != null) return s.length() > 24 ? s.substring(0, 24) : s;
            }
        } catch (Throwable ignored) {
        }
        return "?";
    }

    private static void logExcThrottled(String where, Throwable t) {
        long now = System.currentTimeMillis();
        if (now - lastExcLogAt > 3000) {
            lastExcLogAt = now;
            diag("exception in " + where + ": " + t);
        }
    }


    // ---- test17 boundary filter: NETEGO + AdPreviewConfig (fail-open) ----
    // Cheap: cached unit/Media/AdPreview accessors, early exit for
    // non-feed lists, no sampling vectors. ALL boundary candidates
    // install (test16 top-12 missed the delivery path entirely).
    private static void installNetegoBoundary(ThreadsDexScan.Result r) {
        if (true) return; // test30 disabled: no boundary hooks
        diag("adblock netego scan feedItem=" + r.feedItemClass
                + " unitAccessors=" + r.unitTypeAccessors.size()
                + " boundaryCandidates=" + r.boundary.size());
        if (r.feedItemClass == null || r.unitTypeAccessors.isEmpty()
                || r.boundary.isEmpty()) {
            diag("adblock netego boundary not installing: missing discovery");
            return;
        }
        feedItemClass = null;
        try { feedItemClass = Class.forName(r.feedItemClass, false, loader); }
        catch (Throwable t) { diag("adblock netego feedItem load failed: " + t); return; }
        Method chosen = null;
        for (ThreadsDexScan.MethodRef acc : r.unitTypeAccessors) {
            try {
                Method m = feedItemClass.getDeclaredMethod(acc.methodName);
                Class<?> ret = m.getReturnType();
                if (ret != null && ret.isEnum()) {
                    Object[] cs = ret.getEnumConstants();
                    if (cs != null) {
                        for (Object o : cs) {
                            if (o instanceof Enum
                                    && ((Enum<?>) o).name().toUpperCase(Locale.US)
                                            .contains("NETEGO")) {
                                chosen = m; break;
                            }
                        }
                    }
                }
                if (chosen != null) break;
                if (chosen == null && (ret == String.class
                        || (ret != null && ret.isEnum()))) chosen = m;
            } catch (Throwable ignored) { }
        }
        if (chosen == null) {
            diag("adblock netego boundary not installing: no unit accessor");
            return;
        }
        chosen.setAccessible(true);
        unitAccessorMethod = chosen;
        discoverMediaExtractors();
        final String feedDesc = "L" + r.feedItemClass.replace('.', '/') + ";";
        java.util.List<ThreadsDexScan.MethodRef> ranked =
                new ArrayList<ThreadsDexScan.MethodRef>(r.boundary);
        Collections.sort(ranked, new Comparator<ThreadsDexScan.MethodRef>() {
            @Override public int compare(ThreadsDexScan.MethodRef a,
                                         ThreadsDexScan.MethodRef b) {
                return boundaryScore(b, feedDesc) - boundaryScore(a, feedDesc);
            }
        });
        int installed = 0;
        for (final ThreadsDexScan.MethodRef ref : ranked) {
            try {
                Class<?> cls = Class.forName(ref.className, false, loader);
                Class<?>[] params = new Class<?>[ref.paramDescs.length];
                for (int i = 0; i < params.length; i++) {
                    params[i] = resolveDesc(ref.paramDescs[i]);
                }
                final java.util.List<Integer> listArgs = ref.listArgIndices;
                final boolean returnsList = "Ljava/util/List;".equals(ref.returnDesc);
                Object[] args = new Object[params.length + 1];
                System.arraycopy(params, 0, args, 0, params.length);
                args[params.length] = new XC_MethodHook() {
                    @Override protected void beforeHookedMethod(MethodHookParam param) {
                        boundaryCalls++;
                        String hk = ref.className + "." + ref.methodName;
                        Integer hc = hookCallCounts.get(hk);
                        hookCallCounts.put(hk, Integer.valueOf(
                                hc == null ? 1 : hc.intValue() + 1));
                        try {
                            if (param.args == null) return;
                            for (int idx : listArgs) {
                                if (idx < 0 || idx >= param.args.length) continue;
                                if (!(param.args[idx] instanceof java.util.List)) continue;
                                java.util.List<Object> kept = filterNetego(
                                        (java.util.List<?>) param.args[idx]);
                                if (kept != null) param.args[idx] = kept;
                            }
                        } catch (Throwable ignored) { }
                    }
                    @Override protected void afterHookedMethod(MethodHookParam param) {
                        try {
                            if (returnsList && param.getResult() instanceof java.util.List) {
                                java.util.List<Object> kept = filterNetego(
                                        (java.util.List<?>) param.getResult());
                                if (kept != null) param.setResult(kept);
                            }
                        } catch (Throwable ignored) { }
                    }
                };
                XposedHelpers.findAndHookMethod(cls, ref.methodName, args);
                installed++;
                diag("adblock netego boundary installed: " + ref);
            } catch (Throwable t) {
                diag("adblock netego boundary hook failed " + ref + ": " + t);
            }
        }
        netegoBoundaryInstalled = installed;
        diag("adblock netego boundary hooks installed=" + installed
                + "/" + ranked.size() + " unitAccessor=" + chosen.getName());
    }

    private static int boundaryScore(ThreadsDexScan.MethodRef m, String feedDesc) {
        String c = m.className.toLowerCase(Locale.US);
        int score = 0;
        if (c.contains("mainfeed")) score += 100;
        if (c.contains("delivery")) score += 80;
        if (c.contains("feed")) score += 30;
        for (String d : m.paramDescs) if (feedDesc.equals(d)) score += 60;
        if ("Ljava/util/List;".equals(m.returnDesc)) score += 20;
        if (m.listArgIndices.size() == 1) score += 10;
        return score;
    }

    // Cache feedItem->Media extractors and Media->AdPreviewConfig
    // accessor by type shape (auto-adapt, no obfuscated names).
    private static void discoverMediaExtractors() {
        try {
            if (mediaClass == null) {
                try { mediaClass = Class.forName(MEDIA_CLASS, false, loader); }
                catch (Throwable ignored) { }
            }
            java.util.List<java.lang.reflect.Field> fields =
                    new ArrayList<java.lang.reflect.Field>();
            java.util.List<Method> methods = new ArrayList<Method>();
            if (feedItemClass != null && mediaClass != null) {
                for (java.lang.reflect.Field f : feedItemClass.getDeclaredFields()) {
                    if (f.getType() == mediaClass) {
                        f.setAccessible(true); fields.add(f);
                    }
                }
                for (Method m : feedItemClass.getDeclaredMethods()) {
                    if (m.getParameterTypes().length == 0
                            && m.getReturnType() == mediaClass) {
                        m.setAccessible(true); methods.add(m);
                    }
                }
            }
            mediaExtractorFields = fields;
            mediaExtractorMethods = methods;
            adPreviewMethod = null; adPreviewField = null;
            if (mediaClass != null) {
                for (Method m : mediaClass.getDeclaredMethods()) {
                    if (m.getParameterTypes().length == 0
                            && m.getReturnType().getName().contains("AdPreviewConfig")) {
                        m.setAccessible(true); adPreviewMethod = m; break;
                    }
                }
                if (adPreviewMethod == null) {
                    for (java.lang.reflect.Field f : mediaClass.getDeclaredFields()) {
                        if (f.getType().getName().contains("AdPreviewConfig")) {
                            f.setAccessible(true); adPreviewField = f; break;
                        }
                    }
                }
            }
            diag("adblock boundary extractors fields=" + fields.size()
                    + " methods=" + methods.size()
                    + " adPreview=" + (adPreviewMethod != null
                            ? adPreviewMethod.getName() + "()"
                            : adPreviewField != null ? adPreviewField.getName() : "none"));
        } catch (Throwable t) {
            diag("adblock boundary extractor discovery failed: " + t);
        }
    }

    private static Object extractMedia(Object item) {
        try {
            java.util.List<java.lang.reflect.Field> fields = mediaExtractorFields;
            if (fields != null) {
                for (java.lang.reflect.Field f : fields) {
                    Object v = f.get(item);
                    if (v != null) return v;
                }
            }
            java.util.List<Method> methods = mediaExtractorMethods;
            if (methods != null) {
                for (Method m : methods) {
                    Object v = m.invoke(item);
                    if (v != null) return v;
                }
            }
        } catch (Throwable ignored) { }
        return null;
    }

    private static boolean hasAdPreview(Object media) {
        if (media == null) return false;
        try {
            if (adPreviewMethod != null) return adPreviewMethod.invoke(media) != null;
            if (adPreviewField != null) return adPreviewField.get(media) != null;
        } catch (Throwable ignored) { }
        return false;
    }

    private static String topHookCounts() {
        java.util.List<java.util.Map.Entry<String, Integer>> es =
                new ArrayList<java.util.Map.Entry<String, Integer>>(hookCallCounts.entrySet());
        Collections.sort(es, new Comparator<java.util.Map.Entry<String, Integer>>() {
            @Override public int compare(java.util.Map.Entry<String, Integer> a,
                                         java.util.Map.Entry<String, Integer> b) {
                return b.getValue().intValue() - a.getValue().intValue();
            }
        });
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < Math.min(5, es.size()); i++) {
            if (i > 0) sb.append(',');
            String k = es.get(i).getKey();
            int dot = k.lastIndexOf('.', k.lastIndexOf('.') - 1);
            sb.append(dot >= 0 ? k.substring(dot + 1) : k)
              .append('=').append(es.get(i).getValue());
        }
        return sb.toString();
    }

    // Returns filtered copy only if an item was removed.
    private static java.util.List<Object> filterNetego(java.util.List<?> list) {
        if (list == null || list.isEmpty() || feedItemClass == null
                || unitAccessorMethod == null) return null;
        boolean hasFeedItem = false;
        int probe = Math.min(list.size(), 3);
        for (int i = 0; i < probe; i++) {
            Object o = list.get(i);
            if (o != null && feedItemClass.isInstance(o)) { hasFeedItem = true; break; }
        }
        if (!hasFeedItem) return null;
        int n = list.size();
        boolean[] netego = new boolean[n];
        boolean[] preview = new boolean[n];
        int mediaSeen = 0, previewNonNull = 0;
        for (int i = 0; i < n; i++) {
            Object item = list.get(i);
            if (item == null || !feedItemClass.isInstance(item)) continue;
            String unit = null;
            try {
                Object u = unitAccessorMethod.invoke(item);
                if (u instanceof Enum) unit = ((Enum<?>) u).name();
                else if (u != null) unit = u.toString();
            } catch (Throwable ignored) { }
            if (unit != null) {
                Integer c = unitCounts.get(unit);
                unitCounts.put(unit, Integer.valueOf(c == null ? 1 : c.intValue() + 1));
                String up = unit.toUpperCase(Locale.US);
                if (up.contains("NETEGO")) netego[i] = true;
                if (up.contains("MEDIA")) {
                    mediaSeen++;
                    if (hasAdPreview(extractMedia(item))) {
                        preview[i] = true; previewNonNull++;
                    }
                }
            }
        }
        mediaSeenTotal += mediaSeen;
        previewNonNullTotal += previewNonNull;
        boolean previewGate = mediaSeen > 0 && previewNonNull > 0
                && previewNonNull * 100 <= 40 * mediaSeen;
        java.util.List<Object> kept = null;
        int removedHere = 0;
        for (int i = 0; i < n; i++) {
            if (netego[i] || (previewGate && preview[i])) {
                if (kept == null) kept = new ArrayList<Object>(list.subList(0, i));
                removedHere++;
            } else if (kept != null) {
                kept.add(list.get(i));
            }
        }
        if (removedHere > 0) netegoRemoved += removedHere;
        long now = System.currentTimeMillis();
        if (now - lastNetegoLogAt > 10000) {
            lastNetegoLogAt = now;
            diag("adblock boundary stats calls=" + boundaryCalls
                    + " units=" + unitCounts
                    + " previewNonNull=" + previewNonNullTotal
                    + "/" + mediaSeenTotal
                    + " removed=" + netegoRemoved
                    + " topHooks=" + topHookCounts());
        }
        if (removedHere > 0 && !adToastShown) {
            adToastShown = true;
        }
        return kept;
    }

    private static Context safeOverlayContext(View root) {
        Context base = appCtx;
        if (base == null && root != null && root.getContext() != null) {
            base = root.getContext().getApplicationContext();
        }
        if (base == null && root != null) base = root.getContext();
        if (base == null) throw new IllegalStateException("no context for progress");
        try {
            return new ContextThemeWrapper(base,
                    android.R.style.Theme_Material_Light_NoActionBar);
        } catch (Throwable t) {
            diag("progress safe-context material theme failed, fallback device-default: " + t);
            return new ContextThemeWrapper(base,
                    android.R.style.Theme_DeviceDefault_Light);
        }
    }

    // ---------- save ----------

    private static class SourceBundle {
        List<String> urls = new ArrayList<String>();
        String dashManifest;
        boolean hasAny() {
            return !urls.isEmpty()
                    || (dashManifest != null && dashManifest.contains("<MPD"));
        }
    }

    private static class DashRep {
        String mime, codecs, url;
        long bandwidth;
        int width, height;
    }

    private static class DashSelection {
        DashRep video, audio;
        List<DashRep> videos = new ArrayList<DashRep>();
        int total, videoCount, audioCount;
    }

    private static boolean dashMuxable(String dash) {
        if (dash == null) return false;
        String d = dash.toLowerCase(Locale.US);
        return d.contains("avc1") || d.contains("hev1")
                || d.contains("hvc1") || d.contains("av01")
                || d.contains("vp09"); // AV1/VP9 transcoded to AVC
    }

    // ---------- copy-link save entry (1.6bug14) ----------
    // IG 459 funnel: X.0R8h static share-link dispatch.
    //  A02(Activity,?,LoaderManager,?,UserSession,?,?,?,enum,
    //      Long,Runnable,module,action,Function0,Z,Z)
    //      feed/clips overflow + share sheet media copy;
    //      Function0 capture holds the exact Media wrapper
    //      (clips: X.06ym directly; feed: holder with X.06ym).
    //  A03/A04(...,ReelItem,...,enum,...) story/highlight.
    // Gate: share-target enum name COPY_LINK (QR_CODE etc. pass
    // through untouched). Hook is before-only; the original
    // copy always runs. Seed X.0R8h validated by exact shape;
    // scan fallback via ThreadsDexScan igCopyCandidates (each
    // shape unique in 459). Live-copy/profile-copy siblings
    // carry no Media object and are not hooked.
    private static String copyShapeKind(Method m) {
        if (!Modifier.isStatic(m.getModifiers())
                || m.getReturnType() != void.class) return null;
        Class<?>[] p = m.getParameterTypes();
        if (p.length < 14
                || !"android.app.Activity".equals(p[0].getName())
                || !"androidx.loader.app.LoaderManager".equals(p[2].getName())
                || !"com.instagram.common.session.UserSession".equals(p[4].getName())) {
            return null;
        }
        String kind = null;
        int enumIdx = -1;
        if (p.length == 16
                && p[9] == Long.class && p[10] == Runnable.class
                && p[11] == String.class && p[12] == String.class
                && "kotlin.jvm.functions.Function0".equals(p[13].getName())
                && p[14] == boolean.class && p[15] == boolean.class) {
            kind = "media"; enumIdx = 8;
        } else if (p.length == 14
                && "com.instagram.model.reels.ReelItem".equals(p[6].getName())
                && p[9] == Runnable.class
                && p[10] == String.class && p[11] == String.class
                && p[12] == boolean.class && p[13] == boolean.class) {
            kind = "reel14"; enumIdx = 8;
        } else if (p.length == 15
                && "com.instagram.model.reels.ReelItem".equals(p[6].getName())
                && p[8] == Runnable.class
                && p[9] == String.class && p[10] == String.class
                && p[11] == String.class && p[12] == String.class
                && p[13] == boolean.class && p[14] == boolean.class) {
            kind = "reel15"; enumIdx = 7;
        }
        if (kind == null || !p[enumIdx].isEnum()) return null;
        Object[] consts = p[enumIdx].getEnumConstants();
        if (consts != null) {
            for (Object c : consts) {
                if (c instanceof Enum
                        && "COPY_LINK".equals(((Enum<?>) c).name())) {
                    return kind;
                }
            }
        }
        return null;
    }

    private static synchronized boolean hookCopyMethods(
            Class<?> cls, java.util.List<Method> methods, String via) {
        if (copyHookInstalled) return true;
        StringBuilder names = new StringBuilder();
        int installed = 0;
        for (Method m : methods) {
            final String kind = copyShapeKind(m);
            if (kind == null) continue;
            try {
                XposedBridge.hookAllMethods(cls, m.getName(),
                        new XC_MethodHook() {
                            @Override
                            protected void beforeHookedMethod(
                                    MethodHookParam param) {
                                try {
                                    onCopyHook(param, kind);
                                } catch (Throwable t) {
                                    diag("copy hook error: " + t);
                                }
                            }
                        });
                installed++;
                if (names.length() > 0) names.append(',');
                names.append(m.getName()).append('/').append(kind);
            } catch (Throwable t) {
                diag("copy hook failed " + cls.getName() + "."
                        + m.getName() + ": " + t);
            }
        }
        if (installed > 0) {
            copyHookInstalled = true;
            diag("copy hook installed class=" + cls.getName()
                    + " methods=" + names + " via=" + via);
            return true;
        }
        diag("copy hook installed=0 class=" + cls.getName()
                + " via=" + via);
        return false;
    }

    private static boolean installCopyHookSeed() {
        if (copyHookInstalled) return true;
        try {
            Class<?> cls = Class.forName("X.0R8h", false, loader);
            java.util.List<Method> methods = new ArrayList<Method>();
            int mediaCount = 0;
            for (Method m : cls.getDeclaredMethods()) {
                String kind = copyShapeKind(m);
                if (kind != null) {
                    methods.add(m);
                    if ("media".equals(kind)) mediaCount++;
                }
            }
            if (mediaCount != 1) {
                diag("copy hook seed shape mediaCount=" + mediaCount
                        + " methods=" + methods.size());
                return false;
            }
            return hookCopyMethods(cls, methods, "seed");
        } catch (Throwable t) {
            diag("copy hook seed failed: " + t);
            return false;
        }
    }

    private static boolean installCopyHookFromScan(
            ThreadsDexScan.Result r) {
        if (copyHookInstalled) return true;
        try {
            ThreadsDexScan.MethodRef mediaRef = null;
            int mediaCount = 0;
            for (ThreadsDexScan.MethodRef ref : r.igCopyCandidates) {
                if ("media".equals(ref.accessorName)) {
                    mediaRef = ref;
                    mediaCount++;
                }
            }
            diag("copy hook scan candidates="
                    + r.igCopyCandidates.size()
                    + " media=" + mediaCount);
            if (mediaCount != 1 || mediaRef == null) return false;
            Class<?> cls = Class.forName(mediaRef.className,
                    false, loader);
            java.util.List<Method> methods = new ArrayList<Method>();
            for (ThreadsDexScan.MethodRef ref : r.igCopyCandidates) {
                if (!mediaRef.className.equals(ref.className)) continue;
                Class<?>[] params =
                        new Class<?>[ref.paramDescs.length];
                for (int i = 0; i < params.length; i++) {
                    params[i] = resolveDesc(ref.paramDescs[i]);
                }
                Method m = cls.getDeclaredMethod(ref.methodName,
                        params);
                if (copyShapeKind(m) != null) methods.add(m);
            }
            if (methods.isEmpty()) return false;
            return hookCopyMethods(cls, methods, "scan");
        } catch (Throwable t) {
            diag("copy hook scan install failed: " + t);
            return false;
        }
    }

    private static void onCopyHook(
            XC_MethodHook.MethodHookParam param, String kind) {
        Object[] args = param.args;
        if (args == null) return;
        int enumIdx = "reel15".equals(kind) ? 7 : 8;
        int wantLen = "media".equals(kind) ? 16
                : ("reel14".equals(kind) ? 14 : 15);
        if (args.length != wantLen) return;
        Object target = args[enumIdx];
        if (!(target instanceof Enum)
                || !"COPY_LINK".equals(((Enum<?>) target).name())) {
            return; // QR code / other share targets: untouched
        }
        Object root = "media".equals(kind) ? args[13] : args[6];
        String module = null;
        if ("media".equals(kind) && args[11] instanceof String) {
            module = (String) args[11];
        } else if ("reel14".equals(kind)
                && args[10] instanceof String) {
            module = (String) args[10];
        }
        Object dict = resolveMediaDict(root);
        if (dict == null) {
            diag("copy fired but no unique Media kind=" + kind
                    + " module=" + module + " root="
                    + (root == null ? "null"
                            : root.getClass().getName()));
            return;
        }
        handleCopySave(dict, kind, module);
    }

    // Deterministic Media binding: shallowest unique mediaClass
    // (XDTMediaDict) instance in the capture/ReelItem field
    // graph. Only obfuscated X.* holders are traversed (plus
    // the root and ReelItem); android/androidx/session/logger
    // graphs are never entered. Ambiguity or absence refuses
    // the save instead of guessing (no cross-post mixup).
    private static Object resolveMediaDict(Object root) {
        if (root == null || mediaClass == null) return null;
        if (mediaClass.isInstance(root)) return root;
        // ReelItem: the app's own copy code reads field A1B
        // (459 A03); prefer it over the generic graph scan
        // (ReelItem also carries a second Media wrapper field).
        if ("com.instagram.model.reels.ReelItem"
                .equals(root.getClass().getName())) {
            try {
                java.lang.reflect.Field f =
                        root.getClass().getDeclaredField("A1B");
                f.setAccessible(true);
                Object wrapper = f.get(root);
                Object dict = scanMediaDict(wrapper);
                if (dict != null) return dict;
            } catch (Throwable ignored) {}
        }
        return scanMediaDict(root);
    }

    private static Object scanMediaDict(Object root) {
        if (root == null || mediaClass == null) return null;
        if (mediaClass.isInstance(root)) return root;
        java.util.ArrayDeque<Object[]> queue =
                new java.util.ArrayDeque<Object[]>();
        java.util.IdentityHashMap<Object, Boolean> seen =
                new java.util.IdentityHashMap<Object, Boolean>();
        queue.add(new Object[]{root, Integer.valueOf(0)});
        seen.put(root, Boolean.TRUE);
        java.util.List<Object> found = new ArrayList<Object>();
        int foundDepth = -1;
        int budget = 500;
        while (!queue.isEmpty() && budget-- > 0) {
            Object[] cur = queue.poll();
            Object obj = cur[0];
            int depth = ((Integer) cur[1]).intValue();
            if (foundDepth >= 0 && depth > foundDepth) break;
            if (obj != root && mediaClass.isInstance(obj)) {
                boolean dup = false;
                for (Object f : found) if (f == obj) dup = true;
                if (!dup) found.add(obj);
                foundDepth = depth;
                continue; // never descend into the dict itself
            }
            if (depth >= 4 || foundDepth >= 0) continue;
            if (obj != root && !traversableHolder(obj)) continue;
            Class<?> c = obj.getClass();
            while (c != null && c != Object.class) {
                java.lang.reflect.Field[] fields;
                try {
                    fields = c.getDeclaredFields();
                } catch (Throwable t) {
                    break;
                }
                for (java.lang.reflect.Field f : fields) {
                    if (Modifier.isStatic(f.getModifiers())
                            || f.getType().isPrimitive()) continue;
                    Object v;
                    try {
                        f.setAccessible(true);
                        v = f.get(obj);
                    } catch (Throwable t) {
                        continue;
                    }
                    if (v == null || v instanceof String
                            || v instanceof Number
                            || v instanceof Boolean
                            || v instanceof Enum
                            || v instanceof Class
                            || v instanceof java.util.Collection
                            || v instanceof java.util.Map
                            || v.getClass().isArray()) continue;
                    if (seen.containsKey(v)) continue;
                    seen.put(v, Boolean.TRUE);
                    queue.add(new Object[]{v,
                            Integer.valueOf(depth + 1)});
                }
                c = c.getSuperclass();
            }
        }
        if (found.size() == 1) return found.get(0);
        if (found.size() > 1) {
            diag("copy media ambiguous count=" + found.size()
                    + " depth=" + foundDepth);
        }
        return null;
    }

    private static boolean traversableHolder(Object obj) {
        String n = obj.getClass().getName();
        return n.startsWith("X.")
                || "com.instagram.model.reels.ReelItem".equals(n);
    }

    private static void handleCopySave(Object dict, String kind,
            String module) {
        String id = mediaId(dict);
        String key = (id != null && !"?".equals(id)) ? id
                : "obj:" + System.identityHashCode(dict);
        SourceBundle bundle = extractSource(dict);
        if (!bundle.hasAny()) {
            // Photo post / no playable source: do not consume
            // the first-copy state.
            diag("copy fired no-source id=" + id + " kind=" + kind
                    + " module=" + module);
            toast("Zen：该帖子没有可保存的视频");
            return;
        }
        long now = System.currentTimeMillis();
        boolean audio;
        synchronized (lastCopy) {
            long[] prev = lastCopy.get(key);
            if (prev != null && now - prev[0] < 2000) {
                diag("copy duplicate ignored id=" + id
                        + " dtMs=" + (now - prev[0]));
                return;
            }
            audio = prev != null
                    && now - prev[0] < SECOND_COPY_WINDOW_MS
                    && prev[1] == 0;
            lastCopy.put(key, new long[]{now, audio ? 1 : 0});
            if (lastCopy.size() > 64) {
                java.util.Iterator<java.util.Map.Entry<String, long[]>>
                        it = lastCopy.entrySet().iterator();
                while (it.hasNext()) {
                    if (now - it.next().getValue()[0]
                            > SECOND_COPY_WINDOW_MS) it.remove();
                }
            }
        }
        diag("copy fired mode=" + (audio ? "audio" : "video")
                + " id=" + id + " kind=" + kind
                + " module=" + module
                + " urls=" + bundle.urls.size()
                + " dash=" + (bundle.dashManifest != null));
        enqueueSave(new SaveJob(bundle, !audio, id));
    }

    private static void enqueueSave(SaveJob job) {
        int pos;
        synchronized (SAVE_QUEUE) {
            if (SAVE_QUEUE.size() >= SAVE_QUEUE_MAX) {
                diag("save queue full video=" + job.video + " id=" + job.id);
                progressNote("Zen：保存队列已满，稍后再试");
                hideProgressDelayed();
                return;
            }
            SAVE_QUEUE.addLast(job);
            pos = SAVE_QUEUE.size();
        }
        diag("save queued video=" + job.video + " id=" + job.id
                + " queue=" + pos + " saving=" + SAVING.get());
        progressNote(pos > 1 || SAVING.get()
                ? "Zen：已排队保存" + (job.video ? "视频" : "音频")
                        + "（前面还有 " + (pos - 1) + " 个）"
                : "Zen：开始保存" + (job.video ? "视频" : "音频") + "…");
        if (SAVING.compareAndSet(false, true)) {
            new Thread(new Runnable() {
                @Override public void run() { drainSaveQueue(); }
            }, "zen-ig-save").start();
        }
    }

    private static void drainSaveQueue() {
        try {
            while (true) {
                SaveJob job;
                synchronized (SAVE_QUEUE) { job = SAVE_QUEUE.pollFirst(); }
                if (job == null) break;
                progressNote("Zen：保存" + (job.video ? "视频" : "音频") + "中…");
                try {
                    saveSource(job.bundle, job.video, job.id);
                    progressNote(job.video
                            ? "✓ 视频已保存\nMovies/Instagram"
                            : "✓ 音频已保存\nMusic/Instagram");
                } catch (Throwable t) {
                    diag("save failed: " + t);
                    String msg = t.getMessage();
                    progressNote("Zen：保存失败"
                            + (msg == null ? "" : "：" + msg));
                }
            }
        } finally {
            SAVING.set(false);
            boolean empty;
            synchronized (SAVE_QUEUE) { empty = SAVE_QUEUE.isEmpty(); }
            if (empty) hideProgressDelayed();
            else if (SAVING.compareAndSet(false, true)) {
                new Thread(new Runnable() {
                    @Override public void run() { drainSaveQueue(); }
                }, "zen-ig-save").start();
            }
        }
    }

    private static SourceBundle extractSource(Object media) {
        SourceBundle out = new SourceBundle();
        try {
            if (dashMethod != null) {
                Object d = dashMethod.invoke(media);
                if (d instanceof String && ((String) d).contains("<MPD")) {
                    out.dashManifest = (String) d;
                }
            }
            if (videoVersionsMethod != null) {
                out.urls.addAll(urlsFromVersions(videoVersionsMethod.invoke(media)));
            }
            // 459 generic tree fallback (no named accessors)
            if (out.dashManifest == null) {
                String d = ThreadsVideoSave.treeString(media,
                        "video_dash_manifest");
                if (d != null && d.contains("<MPD")) out.dashManifest = d;
            }
            if (out.urls.isEmpty()) {
                List<?> vv = ThreadsVideoSave.treeList(media,
                        "video_versions");
                if (vv != null) out.urls.addAll(urlsFromVersions(vv));
            }
            if (out.urls.isEmpty()) {
                List<?> kids = ThreadsVideoSave.treeList(media,
                        "carousel_media");
                if (kids != null) {
                    for (Object kid : kids) {
                        if (kid == null) continue;
                        SourceBundle kb = extractSource(kid);
                        out.urls.addAll(kb.urls);
                        if (out.dashManifest == null) {
                            out.dashManifest = kb.dashManifest;
                        }
                        if (!out.urls.isEmpty()) break;
                    }
                }
            }
            if (out.urls.isEmpty() && carouselMethod != null) {
                Object kids = carouselMethod.invoke(media);
                if (kids instanceof List) {
                    for (Object kid : (List<?>) kids) {
                        if (kid != null && mediaClass.isInstance(kid)) {
                            SourceBundle kidBundle = extractSource(kid);
                            out.urls.addAll(kidBundle.urls);
                            if (out.dashManifest == null) {
                                out.dashManifest = kidBundle.dashManifest;
                            }
                        }
                    }
                }
            }
        } catch (Throwable t) {
            diag("extract failed: " + t);
        }
        return out;
    }

    private static List<String> urlsFromVersions(Object versions) {
        List<String> out = new ArrayList<String>();
        if (!(versions instanceof List)) return out;
        String best = null;
        long bestScore = -1;
        for (Object el : (List<?>) versions) {
            if (el == null) continue;
            String url = renditionUrl(el);
            if (url == null) continue;
            long score = renditionScore(el);
            if (score >= bestScore) {
                bestScore = score;
                best = url;
            }
        }
        if (best != null) out.add(best);
        return out;
    }

    private static String renditionUrl(Object el) {
        String treeUrl = ThreadsVideoSave.treeString(el, "url");
        if (treeUrl != null && treeUrl.startsWith("http")) return treeUrl;
        String fallback = null;
        try {
            for (Method m : el.getClass().getMethods()) {
                if (m.getParameterTypes().length != 0) continue;
                if (m.getReturnType() != String.class) continue;
                if (Modifier.isStatic(m.getModifiers())) continue;
                if (m.getDeclaringClass() == Object.class) continue;
                Object v = m.invoke(el);
                if (!(v instanceof String)) continue;
                String s = (String) v;
                if (!s.startsWith("http")) continue;
                if (s.contains(".mp4")) return s;
                if (fallback == null) fallback = s;
            }
        } catch (Throwable ignored) {
        }
        return fallback;
    }

    private static long renditionScore(Object el) {
        long best = -1;
        try {
            for (Method m : el.getClass().getMethods()) {
                if (m.getParameterTypes().length != 0) continue;
                if (m.getReturnType() != Integer.class
                        && m.getReturnType() != int.class) continue;
                if (Modifier.isStatic(m.getModifiers())) continue;
                if (m.getDeclaringClass() == Object.class) continue;
                Object v = m.invoke(el);
                if (v instanceof Number) {
                    long n = ((Number) v).longValue();
                    if (n > best) best = n;
                }
            }
        } catch (Throwable ignored) {
        }
        return best;
    }

    // Parse a DASH MPD: AdaptationSet carries mimeType/codecs that
    // Representation may inherit; BaseURL is the rendition URL.
    // IG serves split renditions (video-only + audio-only), so both
    // must be selected and muxed; the first BaseURL alone is the
    // video-only file that saved unplayable in test5.
    private static DashSelection parseDash(String xml) throws Exception {
        DashSelection sel = new DashSelection();
        XmlPullParser p = XmlPullParserFactory.newInstance().newPullParser();
        p.setInput(new StringReader(xml));
        String setMime = null, setCodecs = null;
        int setWidth = 0, setHeight = 0;
        DashRep cur = null;
        int event = p.getEventType();
        while (event != XmlPullParser.END_DOCUMENT) {
            if (event == XmlPullParser.START_TAG) {
                String tag = p.getName();
                if ("AdaptationSet".equals(tag)) {
                    setMime = p.getAttributeValue(null, "mimeType");
                    setCodecs = p.getAttributeValue(null, "codecs");
                    setWidth = (int) parseLong(p.getAttributeValue(null, "width"));
                    setHeight = (int) parseLong(p.getAttributeValue(null, "height"));
                } else if ("Representation".equals(tag)) {
                    cur = new DashRep();
                    cur.mime = firstNonNull(
                            p.getAttributeValue(null, "mimeType"), setMime);
                    cur.codecs = firstNonNull(
                            p.getAttributeValue(null, "codecs"), setCodecs);
                    cur.bandwidth = parseLong(p.getAttributeValue(null, "bandwidth"));
                    cur.width = (int) parseLong(p.getAttributeValue(null, "width"));
                    if (cur.width == 0) cur.width = setWidth;
                    cur.height = (int) parseLong(p.getAttributeValue(null, "height"));
                    if (cur.height == 0) cur.height = setHeight;
                } else if ("BaseURL".equals(tag) && cur != null) {
                    String u = p.nextText();
                    if (u != null) cur.url = u.trim();
                }
            } else if (event == XmlPullParser.END_TAG) {
                String tag = p.getName();
                if ("Representation".equals(tag) && cur != null) {
                    if (cur.url != null && cur.url.startsWith("http")) {
                        sel.total++;
                        String mime = cur.mime == null ? "" : cur.mime;
                        String codecs = cur.codecs == null ? "" : cur.codecs;
                        if (mime.startsWith("video/")
                                || codecs.startsWith("avc")
                                || codecs.startsWith("hev")
                                || codecs.startsWith("av01")
                                || codecs.startsWith("vp09")
                                || codecs.startsWith("vp08")) {
                            sel.videoCount++;
                            sel.videos.add(cur);
                        } else if (mime.startsWith("audio/")
                                || codecs.startsWith("mp4a")) {
                            sel.audioCount++;
                            if (betterAudio(cur, sel.audio)) sel.audio = cur;
                        }
                    }
                    cur = null;
                } else if ("AdaptationSet".equals(tag)) {
                    setMime = null;
                    setCodecs = null;
                    setWidth = 0;
                    setHeight = 0;
                }
            }
            event = p.next();
        }
        Collections.sort(sel.videos, new Comparator<DashRep>() {
            public int compare(DashRep a, DashRep b) {
                // Quality-first: area wins (1080 AV1 > 720 AVC,
                // AV1 transcoded to AVC); codec only breaks ties.
                long pa = (long) a.width * a.height;
                long pb = (long) b.width * b.height;
                if (pa != pb) return pa > pb ? -1 : 1;
                int ra = codecRank(a), rb = codecRank(b);
                if (ra != rb) return ra - rb;
                if (a.bandwidth != b.bandwidth)
                    return a.bandwidth > b.bandwidth ? -1 : 1;
                return 0;
            }
        });
        sel.video = sel.videos.isEmpty() ? null : sel.videos.get(0);
        StringBuilder reps = new StringBuilder();
        for (DashRep r : sel.videos) {
            if (reps.length() > 0) reps.append(" | ");
            reps.append(r.codecs).append(" ").append(r.width)
                    .append("x").append(r.height)
                    .append(" bw=").append(r.bandwidth);
        }
        diag("dash video reps ranked: " + reps);
        diag("dash representations total=" + sel.total
                + " video=" + sel.videoCount + " audio=" + sel.audioCount
                + " selVideo=" + repSummary(sel.video)
                + " selAudio=" + repSummary(sel.audio));
        return sel;
    }

    private static String firstNonNull(String a, String b) {
        return a != null ? a : b;
    }

    private static long parseLong(String s) {
        try {
            return s == null ? 0 : Long.parseLong(s.trim());
        } catch (Throwable t) {
            return 0;
        }
    }

    // Codec tie-break within equal area: AVC/H.264 first
    // (sample-copy, no quality loss), then HEVC (sample-copy),
    // then AV1/VP9/VP8 (1.6bug15: transcoded to AVC at the same
    // resolution via shared AvcTranscoder -- Zen's gallery cannot
    // play a remuxed AV1 MP4, so remux is only the fallback when
    // transcode times out/fails), then anything else.
    private static int codecRank(DashRep r) {
        String c = r.codecs == null ? "" : r.codecs;
        if (c.startsWith("avc1") || c.startsWith("avc")) return 0;
        if (c.startsWith("hev1") || c.startsWith("hvc1")
                || c.startsWith("hev") || c.startsWith("hvc")) return 1;
        if (c.startsWith("av01") || c.startsWith("vp09")
                || c.startsWith("vp08")) return 2;
        return 3;
    }

    private static boolean betterAudio(DashRep c, DashRep best) {
        if (best == null) return true;
        boolean cMp4a = c.codecs != null && c.codecs.startsWith("mp4a");
        boolean bMp4a = best.codecs != null && best.codecs.startsWith("mp4a");
        if (cMp4a != bMp4a) return cMp4a;
        return c.bandwidth > best.bandwidth;
    }

    // Host + path-type only; never log the signed URL.
    private static String repSummary(DashRep r) {
        if (r == null) return "none";
        String where = "?";
        try {
            URL u = new URL(r.url);
            String path = u.getPath();
            int cut = path.lastIndexOf('/');
            where = u.getHost() + (cut > 0 ? path.substring(0, cut + 1) : "/");
        } catch (Throwable ignored) {
        }
        return r.mime + "/" + r.codecs + " bw=" + r.bandwidth
                + " " + r.width + "x" + r.height + " " + where;
    }

    private static void saveSource(SourceBundle bundle, boolean video, String id)
            throws Exception {
        Context ctx = appContext();
        if (ctx == null) throw new Exception("no app context");
        // DASH first when it carries the needed renditions: IG's
        // progressive URL may be the video-only rendition.
        if (bundle.dashManifest != null) {
            DashSelection sel = parseDash(bundle.dashManifest);
            if (video && sel.video != null && sel.audio != null) {
                try {
                    saveDashVideo(ctx, sel);
                    diag("saved video=true via dash id=" + id);
                    return;
                } catch (Throwable t) {
                    diag("dash video failed, progressive fallback urls="
                            + bundle.urls.size() + " err=" + t);
                    if (bundle.urls.isEmpty()) {
                        if (t instanceof Exception) throw (Exception) t;
                        throw new Exception(String.valueOf(t));
                    }
                }
            }
            if (!video && sel.audio != null) {
                saveDashAudio(ctx, sel);
                diag("saved video=false via dash id=" + id);
                return;
            }
            diag("dash missing needed rendition, progressive fallback urls="
                    + bundle.urls.size());
        }
        if (bundle.urls.isEmpty()) {
            throw new Exception(video
                    ? "dash has no audio rendition"
                    : "dash has no audio rendition");
        }
        saveUrls(bundle.urls, video, id);
    }

    private static void saveDashVideo(Context ctx, DashSelection sel)
            throws Exception {
        long stamp = System.currentTimeMillis();
        File vTmp = new File(ctx.getCacheDir(), "zen_ig_dash_v_" + stamp + ".mp4");
        File aTmp = new File(ctx.getCacheDir(), "zen_ig_dash_a_" + stamp + ".mp4");
        File loudAudio = new File(ctx.getCacheDir(), "zen_ig_dash_loud_" + stamp + ".m4a");
        File out = new File(ctx.getCacheDir(), "zen_ig_dash_out_" + stamp + ".mp4");
        // Quality-first: AV1/VP9 renditions kept at full
        // resolution; 1.6bug15 transcodes them to AVC (gallery
        // cannot play remuxed AV1), remux only as fallback.
        diag("dash selected codec=" + sel.video.codecs + " "
                + sel.video.width + "x" + sel.video.height
                + " bw=" + sel.video.bandwidth);
        try {
            // Parallel: audio + best video rendition together.
            final Exception[] dlErr = new Exception[1];
            Thread audioThread = new Thread(new Runnable() {
                @Override public void run() {
                    try { download(sel.audio.url, aTmp, null); } // 1.6bug39 pill single-feed
                    catch (Exception e) { dlErr[0] = e; }
                }
            }, "zen-ig-audio-dl");
            audioThread.start();
            download(sel.video.url, vTmp, "Zen：下载视频");
            audioThread.join();
            if (dlErr[0] != null) throw dlErr[0];
            if (!isMp4(aTmp) || !hasTrack(aTmp, "audio/")) {
                throw new Exception("dash audio rendition invalid");
            }
            // Loudness is mandatory: audioForMux is the enhanced
            // file; the original track is used only when
            // enhancement itself fails/produces nothing.
            double gain = -1;
            File audioForMux = null;
            String audioSource = "original(enhance-failed)";
            try {
                gain = enhanceAudio(ctx, aTmp, loudAudio);
                if (gain > 0 && hasTrack(loudAudio, "audio/")) {
                    audioForMux = loudAudio;
                    audioSource = "enhanced";
                } else {
                    diag("dash enhance produced no usable audio"
                            + " gain=" + gain + ", original audio mux");
                }
            } catch (Throwable t) {
                diag("dash loudness failed, original audio mux: " + t);
            }
            if (audioForMux == null) {
                extractAudioTrack(aTmp, loudAudio);
                audioForMux = loudAudio;
            }
            diag("dash audioForMux source=" + audioSource
                    + " gain=" + gain + " file=" + audioForMux.getName()
                    + " size=" + audioForMux.length());
            // Try ranked renditions best-first; a codec the muxer
            // rejects (e.g. AV1 on Android 10) falls through to the
            // next representation instead of failing the whole save.
            // Video samples are copied as-is: MP4 is only the
            // container, picture quality is untouched.
            Exception lastError = null;
            List<DashRep> attempts = sel.videos.isEmpty()
                    ? Collections.singletonList(sel.video) : sel.videos;
            for (int i = 0; i < attempts.size(); i++) {
                DashRep rep = attempts.get(i);
                try {
                    diag("dash video attempt " + (i + 1) + "/"
                            + attempts.size() + " " + repSummary(rep));
                    if (i > 0) download(rep.url, vTmp, "Zen：下载视频");
                    if (!isMp4(vTmp)) {
                        throw new Exception("dash video rendition invalid");
                    }
                    if (out.exists()) out.delete();
                    String mode;
                    if (!hasTrack(vTmp, "video/")) {
                        // Android 10 extractor blind to vp09-in-mp4:
                        // hand remux keeps full resolution instead of
                        // retrying every same-codec rendition then
                        // downgrading to progressive 720.
                        Mp4Remux.remuxVideoWithAudio(vTmp, audioForMux, out);
                        mode = "remux-extractor-blind";
                    } else if (needsAvcTranscode(rep, vTmp)) {
                        // AV1/VP9: same-resolution AVC transcode
                        // + enhanced audio; remux fallback inside
                        // on transcode timeout/failure.
                        mode = transcodeOrRemux(ctx, vTmp,
                                audioForMux, out);
                    } else {
                        muxVideoWithAudio(vTmp, audioForMux, out);
                        mode = "mux";
                    }
                    if (!"remux-extractor-blind".equals(mode)) validateAv(out, true, true);
                    else if (out.length() < 1024) throw new Exception("blind remux empty");
                    String ts = new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US)
                            .format(new Date());
                    saveToGallery(ctx, out, "Instagram_" + ts + ".mp4");
                    diag("dash video saved attempt=" + (i + 1)
                            + " codec=" + rep.codecs + " " + rep.width
                            + "x" + rep.height + " bw=" + rep.bandwidth
                            + " mode=" + mode
                            + " out=" + videoInfo(out)
                            + " audioSource=" + audioSource
                            + " gain=" + gain);
                    return;
                } catch (Throwable t) {
                    lastError = t instanceof Exception
                            ? (Exception) t : new Exception(String.valueOf(t));
                    diag("dash video attempt " + (i + 1) + " failed codec="
                            + rep.codecs + " err=" + t);
                }
            }
            // Never empty-handed: save best downloaded original.
            try {
                if (isMp4(vTmp) && hasTrack(vTmp, "video/")) {
                    String ts = new SimpleDateFormat("yyyyMMdd_HHmmss",
                            Locale.US).format(new Date());
                    saveToGallery(ctx, vTmp, "Instagram_" + ts + ".mp4");
                    diag("dash fallback saved original video-only");
                    return;
                }
            } catch (Throwable t) {
                diag("dash original fallback failed: " + t);
            }
            throw lastError != null ? lastError
                    : new Exception("no dash video rendition worked");
        } finally {
            vTmp.delete();
            aTmp.delete();
            loudAudio.delete();
            out.delete();
        }
    }

    // Actual video mime of a downloaded file (null if unreadable).
    private static String videoMime(File file) {
        MediaExtractor ex = new MediaExtractor();
        try {
            ex.setDataSource(file.getAbsolutePath());
            for (int i = 0; i < ex.getTrackCount(); i++) {
                String mime = ex.getTrackFormat(i)
                        .getString(MediaFormat.KEY_MIME);
                if (mime != null && mime.startsWith("video/")) {
                    return mime;
                }
            }
        } catch (Throwable ignored) {
        } finally {
            ex.release();
        }
        return null;
    }

    // One-line diag summary of a built output file.
    private static String videoInfo(File file) {
        MediaExtractor ex = new MediaExtractor();
        try {
            ex.setDataSource(file.getAbsolutePath());
            for (int i = 0; i < ex.getTrackCount(); i++) {
                MediaFormat f = ex.getTrackFormat(i);
                String mime = f.getString(MediaFormat.KEY_MIME);
                if (mime != null && mime.startsWith("video/")) {
                    int w = f.containsKey(MediaFormat.KEY_WIDTH)
                            ? f.getInteger(MediaFormat.KEY_WIDTH) : 0;
                    int h = f.containsKey(MediaFormat.KEY_HEIGHT)
                            ? f.getInteger(MediaFormat.KEY_HEIGHT) : 0;
                    return mime + " " + w + "x" + h
                            + " size=" + file.length();
                }
            }
        } catch (Throwable ignored) {
        } finally {
            ex.release();
        }
        return "unknown size=" + file.length();
    }

    private static long trackDurationMs(File file, String mimePrefix) {
        MediaExtractor ex = new MediaExtractor();
        try {
            ex.setDataSource(file.getAbsolutePath());
            for (int i = 0; i < ex.getTrackCount(); i++) {
                MediaFormat f = ex.getTrackFormat(i);
                String mime = f.getString(MediaFormat.KEY_MIME);
                if (mime != null && mime.startsWith(mimePrefix)
                        && f.containsKey(MediaFormat.KEY_DURATION)) {
                    return f.getLong(MediaFormat.KEY_DURATION) / 1000;
                }
            }
        } catch (Throwable ignored) {
        } finally {
            ex.release();
        }
        return -1;
    }

    // AV1/VP9 (or any non-AVC/HEVC video) must be transcoded:
    // the gallery cannot play it and MediaMuxer rejects the
    // track. Decision uses the downloaded file's real mime,
    // falling back to the manifest codec string.
    private static boolean needsAvcTranscode(DashRep rep, File vFile) {
        String mime = videoMime(vFile);
        if (mime != null) {
            return !mime.contains("avc") && !mime.contains("hevc")
                    && !mime.contains("h265");
        }
        return codecRank(rep) >= 2
                || AvcTranscoder.needsTranscode(rep.codecs);
    }

    // 1.6bug15: AV1/VP9 -> same-resolution AVC via the shared
    // hardware transcoder (extracted from FacebookSave, stall +
    // total-deadline timeouts included), muxed with audioForMux
    // (the loudness-enhanced audio; original only when enhance
    // failed). On transcode timeout/failure, remux the original
    // video with the same audio instead -- never empty-handed.
    // Returns the mode that produced `out`; throws only when
    // both paths fail (caller then tries the next rendition /
    // original fallback).
    private static String transcodeOrRemux(Context ctx, File vFile,
            File audioForMux, File out) throws Exception {
        // 1.6bug18: same-area AVC rendition is already ranked
        // first (codecRank tie-break), so reaching here means
        // no AVC at top resolution. AV1 1080p60 software-decodes
        // on Zen's phone (no AV1 HW decoder): stutter + A/V
        // drift. Transcode to AVC at same resolution; remux
        // original only on transcode timeout/failure.
        File avc = null;
        try {
            avc = AvcTranscoder.transcodeToAvc(ctx, vFile, "zen_ig_avc_",
                    new AvcTranscoder.Log() {
                        public void log(String line) { diag(line); }
                    },
                    new AvcTranscoder.Progress() {
                        // 1.6bug37: label already is
                        // "Zen：转码视频" (double prefix
                        // before); percent only since 1.7fix5,
                        // EMA-smoothed so it does not jump.
                        private long t0;
                        private double etaEma = -1;
                        private int lastPct = -1;
                        private long etaAtMs;
                        public void note(int pct, String label) {
                            long now = System.currentTimeMillis();
                            if (t0 == 0) t0 = now;
                            String text = label + " " + pct + "%";
                            // Transcode pct spans 72..92.
                            // 1.7fix4: heartbeat notes arrive
                            // 1/s at the same pct; pill text must
                            // count down between pct steps,
                            // not freeze (90% sat ~1min).
                            if (pct > 73 && pct < 92) {
                                if (pct != lastPct) {
                                    lastPct = pct;
                                    double elapsed =
                                            (now - t0) / 1000.0;
                                    double eta = elapsed
                                            * (92 - pct)
                                            / Math.max(1, pct - 72);
                                    etaEma = etaEma < 0 ? eta
                                            : etaEma * 0.7 + eta * 0.3;
                                    etaAtMs = now;
                                }
                                double left = Math.max(1, etaEma
                                        - (now - etaAtMs) / 1000.0);
                                text += etaText(left);
                            }
                            progressNote(text);
                        }
                    });
            if (out.exists()) out.delete();
            muxVideoWithAudio(avc, audioForMux, out);
            validateAv(out, true, true);
            diag("transcode-avc done out=" + videoInfo(out));
            return "transcode-avc";
        } catch (Throwable t) {
            diag("transcode failed, remux original: " + t);
            if (out.exists()) out.delete();
            Mp4Remux.remuxVideoWithAudio(vFile, audioForMux, out);
            validateAv(out, true, true);
            diag("remux-original done out=" + videoInfo(out));
            return "remux-original";
        } finally {
            if (avc != null) avc.delete();
        }
    }

    private static void saveDashAudio(Context ctx, DashSelection sel)
            throws Exception {
        long stamp = System.currentTimeMillis();
        File aTmp = new File(ctx.getCacheDir(), "zen_ig_dash_a_" + stamp + ".mp4");
        File m4a = new File(ctx.getCacheDir(), "zen_ig_dash_audio_" + stamp + ".m4a");
        try {
            download(sel.audio.url, aTmp, "Zen：下载音频");
            if (!isMp4(aTmp) || !hasTrack(aTmp, "audio/")) {
                throw new Exception("dash audio rendition invalid");
            }
            double gain = -1;
            boolean enhanced = false;
            try {
                gain = enhanceAudio(ctx, aTmp, m4a);
                enhanced = gain > 0 && hasTrack(m4a, "audio/");
            } catch (Throwable t) {
                diag("dash audio enhance failed, remux: " + t);
            }
            if (!enhanced) extractAudioTrack(aTmp, m4a);
            diag("dash audio loudness gain=" + gain);
            validateAv(m4a, false, true);
            String ts = new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US)
                    .format(new Date());
            saveAudioToMusic(ctx, m4a, "Instagram_" + ts + ".m4a");
        } finally {
            aTmp.delete();
            m4a.delete();
        }
    }

    // Tracks + duration + size gate before MediaStore insert; a
    // video-only file must never be reported as a successful save.
    private static void validateAv(File file, boolean needVideo,
                                   boolean needAudio) throws Exception {
        if (!isMp4(file) || file.length() < 10240) {
            throw new Exception("output too small/not mp4 size=" + file.length());
        }
        MediaExtractor ex = new MediaExtractor();
        try {
            ex.setDataSource(file.getAbsolutePath());
            boolean hasVideo = false, hasAudio = false;
            long durationUs = 0;
            for (int i = 0; i < ex.getTrackCount(); i++) {
                MediaFormat f = ex.getTrackFormat(i);
                String mime = f.getString(MediaFormat.KEY_MIME);
                if (mime != null && mime.startsWith("video/")) hasVideo = true;
                if (mime != null && mime.startsWith("audio/")) hasAudio = true;
                if (f.containsKey(MediaFormat.KEY_DURATION)) {
                    durationUs = Math.max(durationUs,
                            f.getLong(MediaFormat.KEY_DURATION));
                }
            }
            diag("validate " + file.getName() + " size=" + file.length()
                    + " video=" + hasVideo + " audio=" + hasAudio
                    + " durationMs=" + (durationUs / 1000));
            if (needVideo && !hasVideo) throw new Exception("no video track");
            if (needAudio && !hasAudio) throw new Exception("no audio track");
            if (durationUs <= 0) throw new Exception("no duration");
        } finally {
            ex.release();
        }
    }

    private static void saveUrls(List<String> urls, boolean video, String id)
            throws Exception {
        Context ctx = appContext();
        if (ctx == null) throw new Exception("no app context");
        int done = 0;
        Exception lastError = null;
        for (int i = 0; i < urls.size(); i++) {
            File tmp = new File(ctx.getCacheDir(),
                    "zen_ig_" + System.currentTimeMillis() + "_" + i + ".mp4");
            File loudAudio = null, loudVideo = null, m4a = null;
            try {
                download(urls.get(i), tmp, "Zen：下载" + (video ? "视频" : "音频"));
                if (!isMp4(tmp)) throw new Exception("not an mp4");
                String ts = new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US)
                        .format(new Date());
                if (video) {
                    // Progressive fallback is only valid with both
                    // tracks; never save a video-only rendition.
                    validateAv(tmp, true, true);
                    File toSave = tmp;
                    double gain = -1;
                    String audioSource = "original";
                    String mode = "original";
                    // 1.6bug15: a progressive AV1/VP9 file is just
                    // as unplayable in the gallery as a DASH one;
                    // transcode it the same way.
                    boolean transcode = AvcTranscoder
                            .needsTranscode(videoMime(tmp));
                    try {
                        loudAudio = new File(ctx.getCacheDir(),
                                "zen_ig_loud_" + System.currentTimeMillis() + ".m4a");
                        loudVideo = new File(ctx.getCacheDir(),
                                "zen_ig_loud_" + System.currentTimeMillis() + ".mp4");
                        boolean enhanced = false;
                        try {
                            gain = enhanceAudio(ctx, tmp, loudAudio);
                            enhanced = gain > 0
                                    && hasTrack(loudAudio, "audio/");
                        } catch (Throwable t) {
                            diag("loudness failed: " + t);
                        }
                        if (enhanced) {
                            audioSource = "enhanced";
                        } else if (transcode) {
                            // Original audio only on enhance
                            // failure; still needed for the mux.
                            extractAudioTrack(tmp, loudAudio);
                            audioSource = "original(enhance-failed)";
                        }
                        diag("video audioForMux source=" + audioSource
                                + " gain=" + gain
                                + " transcode=" + transcode);
                        if (transcode) {
                            mode = transcodeOrRemux(ctx, tmp,
                                    loudAudio, loudVideo);
                            toSave = loudVideo;
                        } else if (enhanced) {
                            muxVideoWithAudio(tmp, loudAudio, loudVideo);
                            validateAv(loudVideo, true, true);
                            mode = "mux";
                            toSave = loudVideo;
                        }
                    } catch (Throwable t) {
                        diag("loudness/transcode failed, keep original: "
                                + t);
                        toSave = tmp;
                        mode = "original";
                    }
                    diag("video loudness gain=" + gain + " mode=" + mode
                            + " audioSource=" + audioSource
                            + " out=" + videoInfo(toSave));
                    saveToGallery(ctx, toSave, "Instagram_" + ts
                            + (urls.size() > 1 ? "_" + (i + 1) : "") + ".mp4");
                } else {
                    if (!hasTrack(tmp, "audio/")) throw new Exception("no audio track");
                    m4a = new File(ctx.getCacheDir(),
                            "zen_ig_audio_" + System.currentTimeMillis() + ".m4a");
                    boolean enhanced = false;
                    try {
                        enhanced = enhanceAudio(ctx, tmp, m4a) > 0;
                    } catch (Throwable t) {
                        diag("audio enhance failed, remux: " + t);
                    }
                    if (!enhanced) extractAudioTrack(tmp, m4a);
                    validateAv(m4a, false, true);
                    saveAudioToMusic(ctx, m4a, "Instagram_" + ts
                            + (urls.size() > 1 ? "_" + (i + 1) : "") + ".m4a");
                }
                done++;
            } catch (Exception e) {
                lastError = e;
                diag("progressive candidate " + i + " failed: " + e);
            } finally {
                tmp.delete();
                if (loudAudio != null) loudAudio.delete();
                if (loudVideo != null) loudVideo.delete();
                if (m4a != null) m4a.delete();
            }
        }
        if (done == 0) {
            throw lastError != null ? lastError : new Exception("nothing saved");
        }
        diag("saved video=" + video + " count=" + done + " id=" + id);
        // 1.6bug39: no success toast; pill shows 已保存.
    }

    // 1.4.8 progress pill (Xiaohongshu style): dark rounded,
    // bottom-center, shown immediately on click; download/encode
    // % only feed it via progressNote, result stays briefly.
    private static volatile long lastPillDiagAt;
    private static volatile String lastProgressText;
    private static volatile long lastProgressAt;

    // 1.7fix5: ETA removed entirely (Zen 2026-12-24,
    // estimates were never accurate); percent only.
    private static String etaText(double sec) {
        // 1.7fix5: Zen rule 2026-12-24, pill shows
        // percent only, no remaining-seconds ETA.
        return "";
    }

    private static void progressNote(final String text) {
        // 1.6bug16: transcode/download fed a note per frame;
        // each post rescanned window roots on the main thread
        // (flash/lag). Same text or %-updates <250ms apart skip.
        long nowMs = System.currentTimeMillis();
        if (text.equals(lastProgressText)) return;
        if (text.contains("%") && nowMs - lastProgressAt < 250) return;
        lastProgressText = text;
        lastProgressAt = nowMs;
        new Handler(Looper.getMainLooper()).post(new Runnable() {
            @Override public void run() {
                try {
                    progressGen++;
                    // 1.6bug37: bug36 decorView host still
                    // sat right over the share button. Causes:
                    // lastActivity can be the share-sheet /
                    // translucent activity whose decor is
                    // narrower than the screen (centered in
                    // that decor = right on screen), and a
                    // pill reused from a non-FrameLayout host
                    // kept its old LayoutParams + setX/setY
                    // translation. Pick the widest attached
                    // window root, always install fresh
                    // FrameLayout params, clear translation.
                    View host = null;
                    long bestArea = -1;
                    for (View r : windowRoots()) {
                        if (r instanceof ViewGroup
                                && r.isAttachedToWindow()
                                && r.getWidth() > 0
                                && r.getHeight() > 0) {
                            long area = (long) r.getWidth()
                                    * r.getHeight();
                            if (area > bestArea) {
                                bestArea = area;
                                host = r;
                            }
                        }
                    }
                    if (host == null && lastActivity != null
                            && lastActivity.getWindow() != null) {
                        host = lastActivity.getWindow()
                                .getDecorView();
                    }
                    if (!(host instanceof ViewGroup)) return;
                    if (progressView == null) {
                        Context octx = safeOverlayContext(host);
                        progressView = new TextView(octx);
                        progressView.setTextColor(Color.WHITE);
                        progressView.setTextSize(13);
                        progressView.setSingleLine(false);
                        progressView.setMaxLines(2);
                        progressView.setGravity(Gravity.CENTER);
                        progressView.setEllipsize(
                                android.text.TextUtils
                                        .TruncateAt.END);
                        progressView.setPadding(dp(octx, 14), dp(octx, 8),
                                dp(octx, 14), dp(octx, 8));
                        android.graphics.drawable.GradientDrawable bg =
                                new android.graphics.drawable.GradientDrawable();
                        bg.setColor(0xCC222222);
                        bg.setCornerRadius(dp(octx, 16));
                        progressView.setBackground(bg);
                    }
                    if (progressView.getParent() != host) {
                        if (progressView.getParent() != null) {
                            ((ViewGroup) progressView.getParent())
                                    .removeView(progressView);
                        }
                        ((ViewGroup) host).addView(progressView);
                    }
                    progressView.setTranslationX(0f);
                    progressView.setTranslationY(0f);
                    if (host.getWidth() > 0) progressView.setMaxWidth(
                            (int) (host.getWidth() * 0.86f));
                    if (host instanceof FrameLayout) {
                        FrameLayout.LayoutParams lp =
                                new FrameLayout.LayoutParams(
                                ViewGroup.LayoutParams.WRAP_CONTENT,
                                ViewGroup.LayoutParams.WRAP_CONTENT);
                        // 1.6bug39: top-center. Bottom pill
                        // sat on share-sheet avatar/button
                        // rows whatever the margin.
                        lp.gravity = Gravity.TOP
                                | Gravity.CENTER_HORIZONTAL;
                        lp.topMargin = dp(host.getContext(), 112); // 1.6bug60
                        lp.bottomMargin = 0;
                        lp.leftMargin = 0;
                        lp.rightMargin = 0;
                        progressView.setLayoutParams(lp);
                    } else {
                        progressView.setLayoutParams(
                                new ViewGroup.LayoutParams(
                                ViewGroup.LayoutParams.WRAP_CONTENT,
                                ViewGroup.LayoutParams.WRAP_CONTENT));
                        final View h = host;
                        progressView.post(new Runnable() {
                            @Override public void run() {
                                if (progressView == null) return;
                                progressView.setX(Math.max(0,
                                        (h.getWidth()
                                                - progressView
                                                        .getWidth())
                                                / 2f));
                                progressView.setY(
                                        dp(h.getContext(), 112));
                            }
                        });
                    }
                    if (System.currentTimeMillis()
                            - lastPillDiagAt > 10000) {
                        lastPillDiagAt = System.currentTimeMillis();
                        final View fh = host;
                        progressView.post(new Runnable() {
                            @Override public void run() {
                                if (progressView == null) return;
                                diag("pill host="
                                        + fh.getClass().getName()
                                        + " hostW=" + fh.getWidth()
                                        + " hostH=" + fh.getHeight()
                                        + " pillX="
                                        + progressView.getX()
                                        + " pillW="
                                        + progressView.getWidth()
                                        + " act="
                                        + (lastActivity == null
                                                ? "null"
                                                : lastActivity
                                                        .getClass()
                                                        .getName()));
                            }
                        });
                    }
                    // 1.6bug40: no setX correction. Gravity
                    // already centers; setX after width change
                    // left stale pixels (garbled overlap).
                    progressView.setText(text);
                    progressView.setVisibility(View.VISIBLE);
                    progressView.bringToFront();
                    progressView.requestLayout();
                    progressView.invalidate();
                    // Watchdog: if no newer note arrives in 30s
                    // the pill removes itself (never stuck).
                    final int gen = progressGen;
                    new Handler(Looper.getMainLooper())
                            .postDelayed(new Runnable() {
                        @Override public void run() {
                            if (gen != progressGen) return;
                            try {
                                if (progressView != null
                                        && progressView.getParent()
                                                != null) {
                                    ((ViewGroup) progressView
                                            .getParent())
                                            .removeView(progressView);
                                }
                                progressView = null;
                                lastProgressText = null;
                            } catch (Throwable ignored) { }
                        }
                    }, 30000);
                } catch (Throwable t) {
                    logExcThrottled("progress pill", t);
                }
            }
        });
    }

    private static void hideProgressDelayed() {
        // 1.6bug16 race fix: capture the generation ON the main
        // thread, after the final progressNote post has run.
        // Capturing it on the save thread read the pre-note
        // value, the note then bumped it, and the hide was
        // discarded -> "已保存" pill never disappeared.
        final Handler h = new Handler(Looper.getMainLooper());
        h.post(new Runnable() {
            @Override public void run() {
                final int gen = progressGen;
                h.postDelayed(new Runnable() {
                    @Override public void run() {
                        if (gen != progressGen) return;
                        try {
                            if (progressView != null
                                    && progressView.getParent()
                                            != null) {
                                ((ViewGroup) progressView.getParent())
                                        .removeView(progressView);
                            }
                            progressView = null;
                            lastProgressText = null;
                        } catch (Throwable ignored) { }
                    }
                }, 2500);
            }
        });
    }

    private static int dp(Context ctx, float v) {
        return (int) (v * ctx.getResources().getDisplayMetrics().density + 0.5f);
    }

    private static Context appContext() {
        if (appCtx != null) return appCtx;
        try {
            Application app = AndroidAppHelper.currentApplication();
            if (app != null) return app;
        } catch (Throwable ignored) {
        }
        try {
            Class<?> at = Class.forName("android.app.ActivityThread");
            Object app = XposedHelpers.callStaticMethod(at, "currentApplication");
            if (app instanceof Context) return (Context) app;
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static Toast lastToast;
    private static String lastToastMsg;
    private static long lastToastAt;

    private static void toast(final String msg) {
        // 1.6bug39: dedupe + cancel previous. Success pill +
        // success toast overlapped (double toast); success
        // toasts removed at call sites, this guards rest.
        long now = System.currentTimeMillis();
        synchronized (InstagramHook.class) {
            if (msg.equals(lastToastMsg)
                    && now - lastToastAt < 4000) return;
            lastToastMsg = msg;
            lastToastAt = now;
        }
        try {
            new Handler(Looper.getMainLooper()).post(new Runnable() {
                @Override
                public void run() {
                    try {
                        Context ctx = appContext();
                        if (ctx != null) {
                            if (lastToast != null) {
                                try { lastToast.cancel(); }
                                catch (Throwable ignored) {}
                            }
                            Toast t = Toast.makeText(ctx, msg,
                                    Toast.LENGTH_SHORT);
                            t.setGravity(Gravity.TOP
                                    | Gravity.CENTER_HORIZONTAL,
                                    0, dp(ctx, 120));
                            lastToast = t;
                            t.show();
                        }
                    } catch (Throwable ignored) {
                    }
                }
            });
        } catch (Throwable ignored) {
        }
    }

    private static void log(String line) {
        try {
            XposedBridge.log(TAG + line);
        } catch (Throwable ignored) {
        }
    }

    private static void diag(String line) {
        log(line);
        try {
            Context ctx = appContext();
            if (ctx != null) InstagramDiag.send(ctx, line);
        } catch (Throwable ignored) {
        }
    }

    // ---------- loudness / mux / download pipeline ----------
    // Same recipe as Douyin/XHS/Threads: RMS 0.30, gain cap 10x,
    // tanh soft limiter above 0.90, fallback to original on failure.
    static double audioGain(double peakN, double rmsN) {
        if (rmsN <= 0 || peakN <= 0) return -1;
        // Never skip: 1.30x floor even when already loud.
        return Math.max(rawLoudnessGain(rmsN), 1.30);
    }

    // Uncapped-decision gain toward RMS 0.30 (cap 10x), before the
    // skip rules. Used for logging skipped video loudness.
    static double rawLoudnessGain(double rmsN) {
        if (rmsN <= 0) return 0;
        return Math.min(0.34 / rmsN, 10.0);
    }

    // Video-save loudness decision: identical recipe/skip rules to
    // the audio save (gain < 1.2, or peak >= 0.98 with gain <= 2,
    // keeps the original file untouched).
    static double videoLoudnessGain(double peakN, double rmsN) {
        return audioGain(peakN, rmsN);
    }

    private static boolean hasTrack(File file, String mimePrefix) {
        MediaExtractor ex = new MediaExtractor();
        try {
            ex.setDataSource(file.getAbsolutePath());
            for (int i = 0; i < ex.getTrackCount(); i++) {
                String mime = ex.getTrackFormat(i).getString(MediaFormat.KEY_MIME);
                if (mime != null && mime.startsWith(mimePrefix)) return true;
            }
            return false;
        } catch (Throwable t) {
            return false;
        } finally {
            ex.release();
        }
    }

    // Muxes the ORIGINAL video track (copied sample-for-sample, no
    // re-encode) with the loudness-enhanced audio track into a new
    // MP4, interleaved by presentation time. The enhanced audio is
    // offset by the original audio track's first sample time so
    // A/V sync is preserved. Rotation hint is carried over when the
    // source format exposes it. Throws on any problem; the caller
    // then saves the downloaded original instead.
    private static void muxVideoWithAudio(File original, File enhancedAudio,
                                          File out) throws Exception {
        long audioOffsetUs = firstSampleTimeUs(original, "audio/");
        if (audioOffsetUs < 0) audioOffsetUs = 0;
        MediaExtractor vEx = new MediaExtractor();
        MediaExtractor aEx = new MediaExtractor();
        MediaMuxer muxer = null;
        boolean muxerStarted = false;
        try {
            vEx.setDataSource(original.getAbsolutePath());
            aEx.setDataSource(enhancedAudio.getAbsolutePath());
            int vTrack = -1;
            int aTrack = -1;
            MediaFormat vFmt = null;
            MediaFormat aFmt = null;
            for (int i = 0; i < vEx.getTrackCount(); i++) {
                MediaFormat f = vEx.getTrackFormat(i);
                String mime = f.getString(MediaFormat.KEY_MIME);
                if (mime != null && mime.startsWith("video/")) {
                    vTrack = i;
                    vFmt = f;
                    break;
                }
            }
            for (int i = 0; i < aEx.getTrackCount(); i++) {
                MediaFormat f = aEx.getTrackFormat(i);
                String mime = f.getString(MediaFormat.KEY_MIME);
                if (mime != null && mime.startsWith("audio/")) {
                    aTrack = i;
                    aFmt = f;
                    break;
                }
            }
            if (vTrack < 0) throw new Exception("no video track");
            if (aTrack < 0) throw new Exception("no enhanced audio track");
            vEx.selectTrack(vTrack);
            aEx.selectTrack(aTrack);
            muxer = new MediaMuxer(out.getAbsolutePath(),
                    MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
            int rotation = rotationDegrees(vFmt);
            if (rotation != 0) {
                try {
                    muxer.setOrientationHint(rotation);
                } catch (Throwable ignored) {
                }
            }
            int outV = muxer.addTrack(vFmt);
            int outA = muxer.addTrack(aFmt);
            muxer.start();
            muxerStarted = true;
            int bufSize = Math.max(maxInputSize(vFmt), maxInputSize(aFmt));
            ByteBuffer buffer = ByteBuffer.allocate(bufSize);
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            long written = 0;
            long lastVPts = -1, lastAPts = -1;
            while (true) {
                long vTime = vEx.getSampleTime();
                long aTime = aEx.getSampleTime();
                if (vTime < 0 && aTime < 0) break;
                boolean takeVideo = aTime < 0
                        || (vTime >= 0 && vTime <= aTime + audioOffsetUs);
                if (takeVideo) {
                    int size = vEx.readSampleData(buffer, 0);
                    if (size < 0) {
                        // Extractor reported a time but no data;
                        // advance defensively to avoid spinning.
                        if (!vEx.advance()) break;
                        continue;
                    }
                    info.offset = 0;
                    info.size = size;
                    if ((vEx.getSampleFlags()
                            & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                        info.presentationTimeUs = Math.max(vTime, lastVPts + 1);
                        lastVPts = info.presentationTimeUs;
                        info.flags = vEx.getSampleFlags();
                        muxer.writeSampleData(outV, buffer, info);
                        written++;
                    }
                    vEx.advance();
                } else {
                    int size = aEx.readSampleData(buffer, 0);
                    if (size < 0) {
                        if (!aEx.advance()) break;
                        continue;
                    }
                    info.offset = 0;
                    info.size = size;
                    if ((aEx.getSampleFlags()
                            & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                        info.presentationTimeUs = Math.max(
                                aTime + audioOffsetUs, lastAPts + 1);
                        lastAPts = info.presentationTimeUs;
                        info.flags = aEx.getSampleFlags();
                        muxer.writeSampleData(outA, buffer, info);
                        written++;
                    }
                    aEx.advance();
                }
            }
            if (written == 0) throw new Exception("mux wrote no samples");
            muxer.stop();
            muxerStarted = false;
        } finally {
            if (muxer != null) {
                if (muxerStarted) {
                    try {
                        muxer.stop();
                    } catch (Throwable ignored) {
                    }
                }
                try {
                    muxer.release();
                } catch (Throwable ignored) {
                }
            }
            vEx.release();
            aEx.release();
        }
        if (out.length() == 0) throw new Exception("mux output empty");
    }

    private static int maxInputSize(MediaFormat fmt) {
        int size = 1024 * 1024;
        try {
            if (fmt != null && fmt.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) {
                size = Math.max(size, fmt.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE));
            }
        } catch (Throwable ignored) {
        }
        return Math.min(size, 16 * 1024 * 1024);
    }

    private static int rotationDegrees(MediaFormat fmt) {
        try {
            if (fmt != null && fmt.containsKey("rotation-degrees")) {
                int r = fmt.getInteger("rotation-degrees");
                if (r == 90 || r == 180 || r == 270) return r;
            }
        } catch (Throwable ignored) {
        }
        return 0;
    }

    private static long firstSampleTimeUs(File file, String mimePrefix) {
        MediaExtractor ex = new MediaExtractor();
        try {
            ex.setDataSource(file.getAbsolutePath());
            for (int i = 0; i < ex.getTrackCount(); i++) {
                String mime = ex.getTrackFormat(i).getString(MediaFormat.KEY_MIME);
                if (mime != null && mime.startsWith(mimePrefix)) {
                    ex.selectTrack(i);
                    return ex.getSampleTime();
                }
            }
            return -1;
        } catch (Throwable t) {
            return -1;
        } finally {
            ex.release();
        }
    }

    // Lossless remux of the audio track into an .m4a (fallback when
    // no loudness lift is needed or enhancement fails).
    private static void extractAudioTrack(File video, File out) throws Exception {
        MediaExtractor ex = new MediaExtractor();
        ex.setDataSource(video.getAbsolutePath());
        int audioTrack = -1;
        MediaFormat fmt = null;
        for (int i = 0; i < ex.getTrackCount(); i++) {
            MediaFormat f = ex.getTrackFormat(i);
            String mime = f.getString(MediaFormat.KEY_MIME);
            if (mime != null && mime.startsWith("audio/")) {
                audioTrack = i;
                fmt = f;
                break;
            }
        }
        if (audioTrack < 0) {
            ex.release();
            throw new Exception("no audio track");
        }
        ex.selectTrack(audioTrack);
        MediaMuxer muxer = new MediaMuxer(out.getAbsolutePath(),
                MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
        boolean started = false;
        long written = 0;
        try {
            int outTrack = muxer.addTrack(fmt);
            muxer.start();
            started = true;
            ByteBuffer buffer = ByteBuffer.allocate(1024 * 1024);
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            long lastPts = -1;
            while (true) {
                int size = ex.readSampleData(buffer, 0);
                if (size < 0) break;
                if ((ex.getSampleFlags()
                        & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                    info.offset = 0;
                    info.size = size;
                    info.presentationTimeUs = Math.max(
                            ex.getSampleTime(), lastPts + 1);
                    lastPts = info.presentationTimeUs;
                    info.flags = ex.getSampleFlags();
                    muxer.writeSampleData(outTrack, buffer, info);
                    written++;
                }
                ex.advance();
            }
            if (written == 0) throw new Exception("extract wrote no samples");
            muxer.stop();
            started = false;
        } finally {
            if (started) {
                try { muxer.stop(); } catch (Throwable ignored) { }
            }
            try { muxer.release(); } catch (Throwable ignored) { }
            ex.release();
        }
    }

    // Decodes the audio track to PCM, measures peak/RMS, and
    // re-encodes to AAC-LC with a loudness lift (RMS target 0.30,
    // gain cap 10x, tanh soft limiter above 0.90; 192k stereo /
    // 128k mono — the Douyin/XHS recipe). Returns false when no
    // lift is worthwhile; the caller then remuxes losslessly (audio
    // save) or keeps the original MP4 (video save).
    // Encode progress feeds the pill from 10% up.
    // Returns the applied gain (> 0), or the negated raw gain when
    // skipped (0 when there is no audio / silence), so callers can
    // log the decision. Throws when encoding produced no output.
    private static double enhanceAudio(Context ctx, File video, File out)
            throws Exception {
        MediaExtractor ex = new MediaExtractor();
        ex.setDataSource(video.getAbsolutePath());
        int track = -1;
        MediaFormat srcFmt = null;
        for (int i = 0; i < ex.getTrackCount(); i++) {
            MediaFormat f = ex.getTrackFormat(i);
            String mime = f.getString(MediaFormat.KEY_MIME);
            if (mime != null && mime.startsWith("audio/")) {
                track = i;
                srcFmt = f;
                break;
            }
        }
        if (track < 0) {
            ex.release();
            return 0;
        }
        ex.selectTrack(track);
        String mime = srcFmt.getString(MediaFormat.KEY_MIME);
        MediaCodec decoder = MediaCodec.createDecoderByType(mime);
        decoder.configure(srcFmt, null, null, 0);
        decoder.start();

        int sampleRate = srcFmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)
                ? srcFmt.getInteger(MediaFormat.KEY_SAMPLE_RATE) : 44100;
        int channels = srcFmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)
                ? srcFmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT) : 2;

        File pcmFile = new File(ctx.getCacheDir(),
                "zen_ig_pcm_" + System.currentTimeMillis() + ".pcm");
        FileOutputStream pcmOut = new FileOutputStream(pcmFile);
        Loudness.Analyzer analyzer = new Loudness.Analyzer();
        long totalSamples = 0;
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        boolean inDone = false, outDone = false;
        byte[] chunk = new byte[262144];
        while (!outDone) {
            if (!inDone) {
                int idx = decoder.dequeueInputBuffer(10000);
                if (idx >= 0) {
                    ByteBuffer ib = decoder.getInputBuffer(idx);
                    int sz = ex.readSampleData(ib, 0);
                    if (sz < 0) {
                        decoder.queueInputBuffer(idx, 0, 0, 0,
                                MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                        inDone = true;
                    } else {
                        decoder.queueInputBuffer(idx, 0, sz, ex.getSampleTime(), 0);
                        ex.advance();
                    }
                }
            }
            int oidx = decoder.dequeueOutputBuffer(info, 10000);
            if (oidx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                MediaFormat of = decoder.getOutputFormat();
                if (of.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                    sampleRate = of.getInteger(MediaFormat.KEY_SAMPLE_RATE);
                }
                if (of.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                    channels = of.getInteger(MediaFormat.KEY_CHANNEL_COUNT);
                }
            } else if (oidx >= 0) {
                ByteBuffer ob = decoder.getOutputBuffer(oidx);
                if (info.size > 0 && ob != null) {
                    ob.position(info.offset);
                    ob.limit(info.offset + info.size);
                    int n = info.size;
                    while (n > 0) {
                        int r = Math.min(n, chunk.length);
                        ob.get(chunk, 0, r);
                        pcmOut.write(chunk, 0, r);
                        analyzer.addPcm(chunk, r, channels, sampleRate);
                        totalSamples += r / 2;
                        n -= r;
                    }
                }
                decoder.releaseOutputBuffer(oidx, false);
                if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                    outDone = true;
                }
            }
        }
        decoder.stop();
        decoder.release();
        ex.release();
        pcmOut.close();

        Loudness.Plan plan = analyzer.finish();
        double gain = plan.gain;
        diag(plan.diag());
        if (totalSamples == 0 || plan.gain == 0) {
            pcmFile.delete();
            return 0;
        }
        if (plan.skip) {
            pcmFile.delete();
            return -gain;
        }

        MediaFormat outFmt = MediaFormat.createAudioFormat(
                "audio/mp4a-latm", sampleRate, channels);
        outFmt.setInteger(MediaFormat.KEY_BIT_RATE, channels >= 2 ? 192000 : 128000);
        outFmt.setInteger(MediaFormat.KEY_AAC_PROFILE,
                MediaCodecInfo.CodecProfileLevel.AACObjectLC);
        outFmt.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 262144);
        MediaCodec encoder = MediaCodec.createEncoderByType("audio/mp4a-latm");
        encoder.configure(outFmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
        MediaMuxer muxer = new MediaMuxer(out.getAbsolutePath(),
                MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
        encoder.start();
        FileInputStream fis = new FileInputStream(pcmFile);
        boolean inDone2 = false, outDone2 = false, muxerStarted = false;
        long muxSamplesWritten = 0;
        int outTrack = -1;
        long framesQueued = 0;
        long totalFrames = Math.max(1, totalSamples / Math.max(1, channels));
        long encodeT0 = System.currentTimeMillis();
        double encodeEtaEma = -1; // 1.6bug37
        byte[] inChunk = new byte[16384];
        while (!outDone2) {
            if (!inDone2) {
                int idx = encoder.dequeueInputBuffer(10000);
                if (idx >= 0) {
                    ByteBuffer ib = encoder.getInputBuffer(idx);
                    int want = Math.min(inChunk.length, ib.remaining());
                    int rd = fis.read(inChunk, 0, want);
                    if (rd < 0) {
                        encoder.queueInputBuffer(idx, 0, 0,
                                framesQueued * 1000000L / sampleRate,
                                MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                        inDone2 = true;
                    } else {
                        Loudness.apply(inChunk, rd, plan);
                        ib.clear();
                        ib.put(inChunk, 0, rd);
                        long pts = framesQueued * 1000000L / sampleRate;
                        encoder.queueInputBuffer(idx, 0, rd, pts, 0);
                        framesQueued += (rd / 2) / Math.max(1, channels);
                        int pct = (int) (framesQueued * 100 / totalFrames);
                        if (pct >= 10) {
                            double sec = Math.max(0.2,
                                    (System.currentTimeMillis() - encodeT0) / 1000.0);
                            double etaRaw = pct > 0
                                    ? sec * (100 - pct) / pct : 0;
                            encodeEtaEma = encodeEtaEma < 0
                                    ? etaRaw
                                    : encodeEtaEma * 0.7
                                            + etaRaw * 0.3;
                            progressNote("Zen：处理音频 " + pct
                                    + "%" + etaText(encodeEtaEma));
                        }
                    }
                }
            }
            int oidx = encoder.dequeueOutputBuffer(info, 10000);
            if (oidx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                outTrack = muxer.addTrack(encoder.getOutputFormat());
                muxer.start();
                muxerStarted = true;
            } else if (oidx >= 0) {
                ByteBuffer ob = encoder.getOutputBuffer(oidx);
                if (info.size > 0 && muxerStarted && ob != null
                        && (info.flags
                            & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                    ob.position(info.offset);
                    ob.limit(info.offset + info.size);
                    muxer.writeSampleData(outTrack, ob, info);
                    muxSamplesWritten++;
                }
                encoder.releaseOutputBuffer(oidx, false);
                if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                    outDone2 = true;
                }
            }
        }
        fis.close();
        encoder.stop();
        encoder.release();
        boolean muxOk = muxerStarted && muxSamplesWritten > 0;
        if (muxOk) {
            try {
                muxer.stop();
            } catch (Throwable t) {
                // Output may still be valid; caller validates track.
                diag("enhance muxer stop failed samples="
                        + muxSamplesWritten + " err=" + t);
                muxOk = out.length() > 0 && hasTrack(out, "audio/");
            }
        }
        try { muxer.release(); } catch (Throwable ignored) { }
        pcmFile.delete();
        if (!muxOk || out.length() == 0) {
            throw new Exception("audio encode produced no output");
        }
        return gain;
    }

    // MediaStore Audio collection, Music/Threads; _2 retry on
    // insert-null (same ROM quirk as XHS/video).
    private static void saveAudioToMusic(Context ctx, File file, String name)
            throws Exception {
        if (Build.VERSION.SDK_INT >= 29) {
            ContentValues cv = new ContentValues();
            cv.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
            cv.put(MediaStore.MediaColumns.MIME_TYPE, "audio/mp4");
            cv.put(MediaStore.MediaColumns.RELATIVE_PATH, REL_DIR_AUDIO);
            cv.put(MediaStore.MediaColumns.DATE_TAKEN, System.currentTimeMillis());
            cv.put(MediaStore.MediaColumns.DATE_ADDED, System.currentTimeMillis()/1000);
            cv.put(MediaStore.MediaColumns.DATE_MODIFIED, System.currentTimeMillis()/1000);
            ContentResolver cr = ctx.getContentResolver();
            Uri item = cr.insert(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, cv);
            if (item == null) {
                String name2 = name.replaceFirst("(\\.[^.]+)$", "_2$1");
                cv.put(MediaStore.MediaColumns.DISPLAY_NAME, name2);
                item = cr.insert(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, cv);
            }
            if (item == null) throw new Exception("MediaStore insert failed");
            OutputStream os = cr.openOutputStream(item);
            if (os == null) throw new Exception("MediaStore open failed");
            FileInputStream fis = new FileInputStream(file);
            byte[] buf = new byte[65536];
            int n;
            while ((n = fis.read(buf)) > 0) os.write(buf, 0, n);
            fis.close();
            os.close();
        } else {
            File dir = new File(Environment.getExternalStoragePublicDirectory(
                    Environment.DIRECTORY_MUSIC), "Instagram");
            if (!dir.exists()) dir.mkdirs();
            File dst = new File(dir, name);
            FileInputStream fis = new FileInputStream(file);
            FileOutputStream fos = new FileOutputStream(dst);
            byte[] buf = new byte[65536];
            int n;
            while ((n = fis.read(buf)) > 0) fos.write(buf, 0, n);
            fis.close();
            fos.close();
        }
    }

    // Same verified-download pattern as XHS: HTTP 200, Content-Length,
    // truncated check, 500MB cap, progress with % only.
    private static void download(String url, File out, String label) throws Exception {
        Exception last=null;
        for(int a=0;a<3;a++){
            try{ downloadOnce(url,out,label); return; }
            catch(Exception e){ last=e; diag("download retry "+(a+1)+" err="+e); }
        }
        throw last;
    }
    private static void downloadOnce(String url, File out, String label) throws Exception {
        String u = url.startsWith("http://") ? "https://" + url.substring(7) : url;
        HttpURLConnection conn = (HttpURLConnection) new URL(u).openConnection();
        conn.setConnectTimeout(8000);
        conn.setReadTimeout(20000);
        conn.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 10) AppleWebKit/537.36");
        int code = conn.getResponseCode();
        if (code != 200) throw new Exception("http " + code);
        long expected = conn.getContentLengthLong();
        InputStream in = conn.getInputStream();
        BufferedOutputStream fos = new BufferedOutputStream(new FileOutputStream(out), 262144);
        byte[] buf = new byte[262144];
        int n;
        long total = 0;
        long t0 = System.currentTimeMillis();
        long lastUi = 0;
        double speedEma = -1, etaEma = -1; // 1.6bug37
        while ((n = in.read(buf)) > 0) {
            fos.write(buf, 0, n);
            total += n;
            if (total > 500L * 1024 * 1024) throw new Exception("file too large");
            if (label != null) {
                long nowMs = System.currentTimeMillis();
                if (nowMs - lastUi > 250) {
                    lastUi = nowMs;
                    double sec = Math.max(0.2, (nowMs - t0) / 1000.0);
                    double instSpeed = total / sec;
                    // EMA speed (ETA display removed 1.7fix5)
                    // several seconds between updates when
                    // the CDN burst/stalled.
                    speedEma = speedEma < 0 ? instSpeed
                            : speedEma * 0.75 + instSpeed * 0.25;
                    double speed = speedEma;
                    if (expected > 0) {
                        int pct = (int) (total * 100 / expected);
                        double etaRaw = speed > 1
                                ? (expected - total) / speed : 0;
                        etaEma = etaEma < 0 ? etaRaw
                                : etaEma * 0.7 + etaRaw * 0.3;
                        // Gate kept; etaText returns empty /
                        // time for a sane speed estimate.
                        String eta = (total >= 65536
                                && sec >= 1.0 && pct >= 1)
                                ? etaText(etaEma) : "";
                        progressNote(label + " " + pct + "%" + eta);
                    } else {
                        progressNote(label + " 已下" + String.format(Locale.US, "%.1f", total / 1048576.0)
                                + "MB · " + String.format(Locale.US, "%.1f", speed / 1048576.0) + "MB/s");
                    }
                }
            }
        }
        fos.close();
        in.close();
        if (total == 0) throw new Exception("empty download");
        if (expected > 0 && total != expected) {
            throw new Exception("truncated download " + total + "/" + expected);
        }
    }

    private static boolean isMp4(File f) {
        try {
            if (f.length() < 12) return false;
            FileInputStream fis = new FileInputStream(f);
            byte[] head = new byte[12];
            int rd = fis.read(head);
            fis.close();
            return rd == 12 && head[4] == 'f' && head[5] == 't' && head[6] == 'y' && head[7] == 'p';
        } catch (Throwable t) {
            return false;
        }
    }

    // MediaStore Video collection, Movies/Threads; _2 retry on
    // insert-null (same ROM quirk as XHS).
    private static void saveToGallery(Context ctx, File file, String name) throws Exception {
        if (Build.VERSION.SDK_INT >= 29) {
            ContentValues cv = new ContentValues();
            cv.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
            cv.put(MediaStore.MediaColumns.MIME_TYPE, "video/mp4");
            cv.put(MediaStore.MediaColumns.RELATIVE_PATH, REL_DIR);
            cv.put(MediaStore.MediaColumns.DATE_TAKEN, System.currentTimeMillis());
            cv.put(MediaStore.MediaColumns.DATE_ADDED, System.currentTimeMillis()/1000);
            cv.put(MediaStore.MediaColumns.DATE_MODIFIED, System.currentTimeMillis()/1000);
            ContentResolver cr = ctx.getContentResolver();
            Uri item = cr.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, cv);
            if (item == null) {
                String name2 = name.replaceFirst("(\\.[^.]+)$", "_2$1");
                cv.put(MediaStore.MediaColumns.DISPLAY_NAME, name2);
                item = cr.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, cv);
            }
            if (item == null) throw new Exception("MediaStore insert failed");
            OutputStream os = cr.openOutputStream(item);
            if (os == null) throw new Exception("MediaStore open failed");
            FileInputStream fis = new FileInputStream(file);
            byte[] buf = new byte[65536];
            int n;
            while ((n = fis.read(buf)) > 0) os.write(buf, 0, n);
            fis.close();
            os.close();
        } else {
            File dir = new File(Environment.getExternalStoragePublicDirectory(
                    Environment.DIRECTORY_MOVIES), "Instagram");
            if (!dir.exists()) dir.mkdirs();
            File dst = new File(dir, name);
            FileInputStream fis = new FileInputStream(file);
            FileOutputStream fos = new FileOutputStream(dst);
            byte[] buf = new byte[65536];
            int n;
            while ((n = fis.read(buf)) > 0) fos.write(buf, 0, n);
            fis.close();
            fos.close();
        }
    }

}
