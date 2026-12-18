package com.zen.douyinaudio;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

// Fail-open ad classifier for Threads feed items (pure Java, JVM-testable).
//
// v3.29: rewritten after offline analysis of the real Threads 457 dex.
// The feed item is a union class (e.g. X.5eZ) whose unit-type enum
// (e.g. X.3AH) has OBFUSCATED constant names (A04, A05, ...) — but each
// constant carries the real name as a String field, so .name() may be
// lowercase ("ad") and .toString() the uppercase value ("AD") (or the
// other way round). The classifier therefore checks BOTH accessors,
// uppercased. It also treats a non-null Ad4ad field as an ad, and probes
// raw Pando trees (TreeJNI) by field name, since the Pando layer's items
// are trees, not union objects. Anything unknown is organic.
public final class ThreadsAdCheck {

    private static final Set<String> AD_EXACT = new HashSet<String>();

    static {
        AD_EXACT.add("AD");
        AD_EXACT.add("AD4AD");
        AD_EXACT.add("INTENT_AWARE_AD_PIVOT");
        AD_EXACT.add("STAND_ALONE_MULTI_AD_PIVOT");
        AD_EXACT.add("ADS_FEEDBACK_INTERFACE");
    }

    // Unobfuscated Pando schema type marking an ad-for-ad unit. A
    // non-null field of this type on a feed item means the item is an ad.
    private static final String AD4AD_TYPE =
            "com.instagram.model.reels.netego.Ad4adDictImpl";
    private static final String TREE_JNI_CLASS = "com.facebook.pando.TreeJNI";
    // Pando field names that may mark an ad in the feed response. The
    // exact set is best-effort (fail-open): a missing field simply does
    // not match.
    private static final String[] TREE_BOOL_FIELDS = {
            "is_sponsored", "isSponsored", "is_ad"
    };
    private static final String[] TREE_TAG_FIELDS = {
            "sponsor_tag", "sponsor_tags"
    };
    private static final String[] TREE_TYPE_FIELDS = {
            "unit_type", "feed_unit_type"
    };

    private interface Accessor {
        Enum<?> unitEnum(Object item);
    }

    private static final class FieldAccessor implements Accessor {
        private final Field f;

        FieldAccessor(Field f) {
            this.f = f;
        }

        public Enum<?> unitEnum(Object item) {
            try {
                Object v = f.get(item);
                return v instanceof Enum ? (Enum<?>) v : null;
            } catch (Throwable ignored) {
                return null;
            }
        }
    }

    private static final class MethodAccessor implements Accessor {
        private final Method m;

        MethodAccessor(Method m) {
            this.m = m;
        }

        public Enum<?> unitEnum(Object item) {
            try {
                Object v = m.invoke(item);
                return v instanceof Enum ? (Enum<?>) v : null;
            } catch (Throwable ignored) {
                return null;
            }
        }
    }

    private static final class NestedAccessor implements Accessor {
        private final Field outer;
        private final Accessor inner;

        NestedAccessor(Field o, Accessor i) {
            outer = o;
            inner = i;
        }

        public Enum<?> unitEnum(Object item) {
            try {
                Object v = outer.get(item);
                return v == null ? null : inner.unitEnum(v);
            } catch (Throwable ignored) {
                return null;
            }
        }
    }

    private static final Accessor NONE = new Accessor() {
        public Enum<?> unitEnum(Object item) {
            return null;
        }
    };

    // Per-class accessor cache: reflection runs once per element class, not
    // once per item. ConcurrentHashMap, no global lock (hook code runs on
    // multiple threads and can re-enter class init).
    private static final ConcurrentHashMap<Class<?>, Accessor> CACHE =
            new ConcurrentHashMap<Class<?>, Accessor>();
    private static final ConcurrentHashMap<Class<?>, Field> AD4AD_CACHE =
            new ConcurrentHashMap<Class<?>, Field>();

    // Lazily resolved TreeJNI probe methods (resolved on first use; null
    // when unavailable, e.g. off-device unit tests).
    private static volatile Method treeGetBoolean;
    private static volatile Method treeHasField;
    private static volatile Method treeGetString;
    private static volatile boolean treeMethodsResolved = false;

    private ThreadsAdCheck() {
    }

    // App's own sponsored判定 (v3.36): static (feedItem)->boolean
    // discovered by ThreadsHook from the dex anchor string
    // "BarcelonaFeedSponsoredModelIdentifier" (457: X.04Z.A01).
    // Ads are ordinary THREAD-unit posts whose Media carries the
    // sponsored mark, so unit/Ad4ad checks alone never see them.
    // Null = not installed (fail-open, previous behaviour).
    private static volatile Method sponsoredCheckMethod;
    private static volatile Class<?> sponsoredFeedItemClass;

    public static void setSponsoredCheck(Method m, Class<?> feedItemClass) {
        sponsoredCheckMethod = m;
        sponsoredFeedItemClass = feedItemClass;
    }

    // True only when the app's own check says sponsored. Fail-open
    // on any error / wrong type / not installed. Never throws.
    public static boolean isSponsoredByAppCheck(Object item) {
        try {
            Method m = sponsoredCheckMethod;
            Class<?> fc = sponsoredFeedItemClass;
            if (m == null || fc == null || item == null) return false;
            if (!fc.isInstance(item)) return false;
            Object v = m.invoke(null, item);
            return Boolean.TRUE.equals(v);
        } catch (Throwable ignored) {
            return false;
        }
    }

    // Row-level sponsored判定 (v3.37 cold-start filter): the same
    // helper chain the feed's mapToFeedRows combine lambda uses to
    // label a row item "ad"/"post" (457: X.4DA.A00(wrapper)->Media,
    // X.05D.A00(Media-as-tree)->model, X.05F.A00(model)->boolean
    // reading is_sponsored). Discovered by shape in ThreadsDexScan,
    // validated exactly-one, installed by ThreadsHook. Null = not
    // installed (fail-open: row items pass through unfiltered).
    private static volatile Method rowMediaExtractor;
    private static volatile Method rowSponsoredWrap;
    private static volatile Method rowSponsoredCheck;
    private static volatile Class<?> rowWrapperClass;
    private static volatile Class<?> rowMediaClass;

    public static void setRowSponsoredChain(Method extractor, Method wrap,
                                            Method check,
                                            Class<?> wrapperClass,
                                            Class<?> mediaClass) {
        rowMediaExtractor = extractor;
        rowSponsoredWrap = wrap;
        rowSponsoredCheck = check;
        rowWrapperClass = wrapperClass;
        rowMediaClass = mediaClass;
    }

    public static boolean rowSponsoredChainInstalled() {
        return rowMediaExtractor != null && rowSponsoredWrap != null
                && rowSponsoredCheck != null;
    }

    // True only when the app's own row chain proves the item
    // sponsored. Non-thread wrappers (recommendations / suggested /
    // netego) yield a null Media from the extractor and pass;
    // any error / wrong type / not installed passes (fail-open).
    // Never throws.
    public static boolean isSponsoredRowItem(Object wrapper) {
        try {
            Method extractor = rowMediaExtractor;
            Method wrap = rowSponsoredWrap;
            Method check = rowSponsoredCheck;
            Class<?> wc = rowWrapperClass;
            Class<?> mc = rowMediaClass;
            if (extractor == null || wrap == null || check == null
                    || wc == null || mc == null || wrapper == null) {
                return false;
            }
            if (!wc.isInstance(wrapper)) return false;
            Object media = extractor.invoke(null, wrapper);
            if (media == null || !mc.isInstance(media)) return false;
            Object model = wrap.invoke(null, media);
            if (model == null) return false;
            Object v = check.invoke(null, model);
            return Boolean.TRUE.equals(v);
        } catch (Throwable ignored) {
            return false;
        }
    }

    public static boolean isAdUnitName(String name) {
        if (name == null) return false;
        String n = name.toUpperCase(java.util.Locale.US);
        // Recommendation units are always organic.
        if (n.contains("NETEGO") || n.startsWith("SUGGESTED_")) return false;
        if (AD_EXACT.contains(n)) return true;
        if (n.startsWith("AD_")) return true;
        if (n.endsWith("_AD")) return true;
        return false;
    }

    public static boolean isAd(Object item) {
        if (item == null) return false;
        if (isSponsoredByAppCheck(item)) return true;
        if (isAdTree(item)) return true;
        if (hasAd4adField(item)) return true;
        Accessor a = accessorFor(item.getClass());
        if (a == NONE) return false;
        Enum<?> e;
        try {
            e = a.unitEnum(item);
        } catch (Throwable ignored) {
            return false;
        }
        if (e == null) return false;
        // Check both accessors: .name() may be lowercase ("ad") while
        // .toString() returns the stored value ("AD"), or vice versa.
        return isAdUnitName(e.name()) || isAdUnitName(e.toString());
    }

    // New list minus ad items (null-safe; never throws).
    public static List<Object> filterAds(List<?> in) {
        List<Object> out = new ArrayList<Object>();
        if (in == null) return out;
        for (Object o : in) {
            boolean ad = false;
            try {
                ad = isAd(o);
            } catch (Throwable ignored) {
                ad = false;
            }
            if (!ad) out.add(o);
        }
        return out;
    }

    // In-place removal; returns removed count. May throw
    // UnsupportedOperationException for unmodifiable lists (caller handles).
    public static int removeAdsInPlace(List<?> list) {
        if (list == null || list.isEmpty()) return 0;
        int removed = 0;
        Iterator<?> it = list.iterator();
        while (it.hasNext()) {
            Object o = it.next();
            boolean ad = false;
            try {
                ad = isAd(o);
            } catch (Throwable ignored) {
                ad = false;
            }
            if (ad) {
                it.remove();
                removed++;
            }
        }
        return removed;
    }

    // --- Ad4ad field signal ---

    private static boolean hasAd4adField(Object item) {
        try {
            Class<?> c = item.getClass();
            Field f = AD4AD_CACHE.get(c);
            if (f == null) {
                f = findAd4adField(c);
                if (f != null) AD4AD_CACHE.putIfAbsent(c, f);
            }
            if (f == null) return false;
            return f.get(item) != null;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static Field findAd4adField(Class<?> c) {
        for (Class<?> k = c; k != null && k != Object.class; k = k.getSuperclass()) {
            Field[] fields;
            try {
                fields = k.getDeclaredFields();
            } catch (Throwable ignored) {
                continue;
            }
            for (Field f : fields) {
                if (AD4AD_TYPE.equals(f.getType().getName())) {
                    try {
                        f.setAccessible(true);
                    } catch (Throwable ignored) {
                        continue;
                    }
                    return f;
                }
            }
        }
        return null;
    }

    // --- Pando tree probing ---

    // True if this item is a Pando tree (TreeJNI or a subclass of it).
    private static boolean isTree(Object item) {
        for (Class<?> k = item.getClass(); k != null; k = k.getSuperclass()) {
            if (TREE_JNI_CLASS.equals(k.getName())) return true;
        }
        return false;
    }

    private static boolean isAdTree(Object item) {
        if (!isTree(item)) return false;
        resolveTreeMethods(item);
        if (treeGetBoolean == null && treeHasField == null
                && treeGetString == null) {
            return false;
        }
        try {
            if (treeGetBoolean != null) {
                for (String f : TREE_BOOL_FIELDS) {
                    Object v = treeGetBoolean.invoke(item, f);
                    if (Boolean.TRUE.equals(v)) return true;
                }
            }
            if (treeHasField != null) {
                for (String f : TREE_TAG_FIELDS) {
                    Object v = treeHasField.invoke(item, f);
                    if (Boolean.TRUE.equals(v)) return true;
                }
            }
            if (treeGetString != null) {
                for (String f : TREE_TYPE_FIELDS) {
                    Object v = treeGetString.invoke(item, f);
                    if (v instanceof String && isAdUnitName((String) v)) return true;
                }
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    private static void resolveTreeMethods(Object item) {
        if (treeMethodsResolved) return;
        treeMethodsResolved = true;
        try {
            Class<?> tree = Class.forName(TREE_JNI_CLASS, false,
                    item.getClass().getClassLoader());
            try {
                treeGetBoolean = tree.getMethod("getBooleanValue", String.class);
            } catch (Throwable ignored) {
            }
            try {
                treeHasField = tree.getMethod("hasFieldValue", String.class);
            } catch (Throwable ignored) {
            }
            try {
                treeGetString = tree.getMethod("getStringValue", String.class);
            } catch (Throwable ignored) {
            }
        } catch (Throwable ignored) {
        }
    }

    // --- enum accessor resolution ---

    private static Accessor accessorFor(Class<?> c) {
        Accessor a = CACHE.get(c);
        if (a != null) return a;
        Accessor resolved = resolve(c, 0);
        if (resolved == null) resolved = NONE;
        Accessor prev = CACHE.putIfAbsent(c, resolved);
        return prev != null ? prev : resolved;
    }

    // Preference order: an enum accessor whose enum type declares a known
    // ad or recommendation constant; else the first enum field/method found;
    // else one level of nesting into a plain object field (depth <= 1).
    private static Accessor resolve(Class<?> c, int depth) {
        Accessor fallback = null;
        for (Class<?> k = c; k != null && k != Object.class; k = k.getSuperclass()) {
            Field[] fields;
            try {
                fields = k.getDeclaredFields();
            } catch (Throwable ignored) {
                continue;
            }
            for (Field f : fields) {
                if (!f.getType().isEnum()) continue;
                try {
                    f.setAccessible(true);
                } catch (Throwable ignored) {
                    continue;
                }
                FieldAccessor acc = new FieldAccessor(f);
                if (fallback == null) fallback = acc;
                if (enumTypeMentionsAds(f.getType())) return acc;
            }
        }
        for (Class<?> k = c; k != null && k != Object.class; k = k.getSuperclass()) {
            Method[] methods;
            try {
                methods = k.getDeclaredMethods();
            } catch (Throwable ignored) {
                continue;
            }
            for (Method m : methods) {
                if (m.getParameterTypes().length != 0) continue;
                if (Modifier.isStatic(m.getModifiers())) continue;
                if (!m.getReturnType().isEnum()) continue;
                try {
                    m.setAccessible(true);
                } catch (Throwable ignored) {
                    continue;
                }
                MethodAccessor acc = new MethodAccessor(m);
                if (fallback == null) fallback = acc;
                if (enumTypeMentionsAds(m.getReturnType())) return acc;
            }
        }
        if (fallback != null) return fallback;
        if (depth < 1) {
            for (Class<?> k = c; k != null && k != Object.class; k = k.getSuperclass()) {
                Field[] fields;
                try {
                    fields = k.getDeclaredFields();
                } catch (Throwable ignored) {
                    continue;
                }
                for (Field f : fields) {
                    Class<?> t = f.getType();
                    if (t.isPrimitive() || t.isEnum() || t.isArray()
                            || t == String.class || Number.class.isAssignableFrom(t)
                            || t == Boolean.class
                            || java.util.Collection.class.isAssignableFrom(t)
                            || java.util.Map.class.isAssignableFrom(t)) {
                        continue;
                    }
                    Accessor inner = resolve(t, depth + 1);
                    if (inner != null) {
                        try {
                            f.setAccessible(true);
                        } catch (Throwable ignored) {
                            continue;
                        }
                        return new NestedAccessor(f, inner);
                    }
                }
            }
        }
        return null;
    }

    // Does this enum type declare a constant whose name (or toString
    // value), uppercased, is a known ad or recommendation unit? The
    // constants' names may be obfuscated or lowercase in 457.
    private static boolean enumTypeMentionsAds(Class<?> enumType) {
        try {
            Object[] constants = enumType.getEnumConstants();
            if (constants == null) return false;
            for (Object o : constants) {
                Enum<?> e = (Enum<?>) o;
                if (isAdUnitName(e.name()) || isAdUnitName(e.toString())) return true;
                String n = e.name().toUpperCase(java.util.Locale.US);
                if (n.contains("NETEGO") || n.startsWith("SUGGESTED_")) return true;
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    // Diagnostic one-liner for a feed/tree item (restored v3.39;
    // used by the Pando layer sampler). Never throws.
    public static String describeItem(Object item) {
        try {
            if (item == null) return "null";
            String cls = item.getClass().getSimpleName();
            String unit = "?";
            Accessor a = accessorFor(item.getClass());
            if (a != NONE) {
                Enum<?> e = a.unitEnum(item);
                if (e != null) unit = e.name() + "/" + e.toString();
            }
            return "cls=" + cls + " unit=" + unit
                    + " ad4ad=" + hasAd4adField(item)
                    + " isAd=" + isAd(item);
        } catch (Throwable t) {
            return "describe failed: " + t;
        }
    }

}
