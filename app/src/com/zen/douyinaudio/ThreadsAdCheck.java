package com.zen.douyinaudio;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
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
            "is_sponsored", "isSponsored"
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

    // One-line description of a feed item for diagnostics: element
    // class, unit-type enum name()/toString(), Ad4ad-field presence,
    // and the classifier's verdict. Never throws; reuses the cached
    // accessor, so it is cheap enough to call on sampled items only.
    // (v3.32: answers "ad items present but unrecognised?" on-device.
    // A sample showing unit=AD/AD but isAd=false would be a definite
    // classifier bug; unit=THREAD isAd=false is organic.)
    public static String describeItem(Object item) {
        if (item == null) return "null";
        try {
            String cls = item.getClass().getSimpleName();
            String unit = "?";
            try {
                Accessor a = accessorFor(item.getClass());
                if (a != NONE) {
                    Enum<?> e = a.unitEnum(item);
                    if (e != null) unit = e.name() + "/" + e.toString();
                }
            } catch (Throwable ignored) {
            }
            boolean ad4ad = false;
            try {
                ad4ad = hasAd4adField(item);
            } catch (Throwable ignored) {
            }
            boolean ad = false;
            try {
                ad = isAd(item);
            } catch (Throwable ignored) {
            }
            return "cls=" + cls + " unit=" + unit + " ad4ad=" + ad4ad + " isAd=" + ad;
        } catch (Throwable t) {
            return "describe failed: " + t;
        }
    }

    // The unit-type value the classifier reads, as a single
    // uppercased key for diagnostics (v3.35). The enum's name(), or
    // its toString() when the name is obfuscated (457: name "A04",
    // toString "AD"). "?" when no unit is readable. An item whose
    // unit is organic but whose Ad4ad field is set reports
    // "AD4AD(field)" so the field signal is not hidden by the unit.
    // Pando trees report their unit_type string field. Never throws.
    public static String unitNameOf(Object item) {
        if (item == null) return "?";
        try {
            if (isTree(item)) {
                String t = treeUnitType(item);
                if (t != null && !t.isEmpty()) {
                    return t.toUpperCase(java.util.Locale.US);
                }
                return "?";
            }
            Accessor a = accessorFor(item.getClass());
            if (a != NONE) {
                Enum<?> e = a.unitEnum(item);
                if (e != null) {
                    String n = e.name();
                    String t = e.toString();
                    String key = n;
                    if (!n.equals(t)
                            && (isAdUnitName(t) || looksObfuscated(n))) {
                        key = t;
                    }
                    key = key.toUpperCase(java.util.Locale.US);
                    if (isAdUnitName(key)) return key;
                    if (hasAd4adField(item)) return "AD4AD(field)";
                    return key;
                }
            }
            if (hasAd4adField(item)) return "AD4AD(field)";
        } catch (Throwable ignored) {
        }
        return "?";
    }

    // 457-style obfuscated enum constant name: "A04", "AA0" — short,
    // starts with 'A', carries a digit. Real unit names ("AD",
    // "THREAD") never look like this.
    private static boolean looksObfuscated(String n) {
        if (n == null || n.length() != 3) return false;
        if (n.charAt(0) != 'A') return false;
        return Character.isDigit(n.charAt(1))
                || Character.isDigit(n.charAt(2));
    }

    // Row-pipeline sampler unit (v3.35): the row mapper's item
    // argument is a thin wrapper (X.3zX in 457: a single-field data
    // class) around the payload (X.756), which carries the unit-type
    // enum via a no-arg accessor (BaI()). unitNameOf already covers
    // one level of nesting through the classifier's NestedAccessor;
    // unwrap explicitly as well (at most twice) for deeper chains.
    // Only plain-object fields are followed — never JDK, String,
    // number, boolean, collection or map values. Never throws.
    public static String rowUnitOf(Object item) {
        if (item == null) return "?";
        Object cur = item;
        for (int depth = 0; depth <= 2; depth++) {
            String u = unitNameOf(cur);
            if (!"?".equals(u)) return u;
            Object next = singlePayloadField(cur);
            if (next == null || next == cur) return "?";
            cur = next;
        }
        return "?";
    }

    private static Object singlePayloadField(Object o) {
        try {
            Class<?> c = o.getClass();
            if (c.getName().startsWith("java.")) return null;
            for (Class<?> k = c; k != null && k != Object.class;
                    k = k.getSuperclass()) {
                Field[] fields;
                try {
                    fields = k.getDeclaredFields();
                } catch (Throwable ignored) {
                    continue;
                }
                for (Field f : fields) {
                    if (Modifier.isStatic(f.getModifiers())) continue;
                    Class<?> t = f.getType();
                    if (t.isPrimitive() || t.isEnum() || t.isArray()
                            || t == String.class
                            || Number.class.isAssignableFrom(t)
                            || t == Boolean.class
                            || java.util.Collection.class.isAssignableFrom(t)
                            || java.util.Map.class.isAssignableFrom(t)) {
                        continue;
                    }
                    try {
                        f.setAccessible(true);
                        Object v = f.get(o);
                        if (v != null) return v;
                    } catch (Throwable ignored) {
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    // Full-batch unit distribution (v3.35): count of the unit value
    // the classifier reads across the WHOLE list (not just the first
    // 3 samples), e.g. "items=157 THREAD=150 AD=3 AD4AD=1 ?=2".
    // First-seen key order. Never throws.
    public static String batchUnitDistribution(List<?> list) {
        if (list == null) return "items=0";
        Map<String, Integer> counts = new LinkedHashMap<String, Integer>();
        for (Object o : list) {
            String u;
            try {
                u = unitNameOf(o);
            } catch (Throwable ignored) {
                u = "?";
            }
            Integer c = counts.get(u);
            counts.put(u, c == null ? 1 : c + 1);
        }
        StringBuilder sb = new StringBuilder();
        sb.append("items=").append(list.size());
        for (Map.Entry<String, Integer> e : counts.entrySet()) {
            sb.append(' ').append(e.getKey()).append('=').append(e.getValue());
        }
        return sb.toString();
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

    // The unit_type string field of a Pando tree, or null (v3.35:
    // used by unitNameOf so tree items report a unit instead of "?").
    private static String treeUnitType(Object item) {
        resolveTreeMethods(item);
        if (treeGetString == null) return null;
        try {
            for (String f : TREE_TYPE_FIELDS) {
                Object v = treeGetString.invoke(item, f);
                if (v instanceof String && !((String) v).isEmpty()) {
                    return (String) v;
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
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
}
