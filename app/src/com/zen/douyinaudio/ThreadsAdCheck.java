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

// Fail-open ad classifier for Threads feed items (pure Java, JVM-testable):
// finds the feed unit-type enum on an item — a direct enum field, or a
// no-arg method returning an enum (one level of nesting into a plain
// object field is allowed) — and checks its constant name against known
// ad values. Anything unknown is organic. The bare word "ad" is never
// used as a search marker; only whole enum constant names count.
public final class ThreadsAdCheck {

    private static final Set<String> AD_EXACT = new HashSet<String>();

    static {
        AD_EXACT.add("AD");
        AD_EXACT.add("AD4AD");
        AD_EXACT.add("INTENT_AWARE_AD_PIVOT");
        AD_EXACT.add("STAND_ALONE_MULTI_AD_PIVOT");
        AD_EXACT.add("ADS_FEEDBACK_INTERFACE");
    }

    private interface Accessor {
        String unitName(Object item);
    }

    private static final class FieldAccessor implements Accessor {
        private final Field f;

        FieldAccessor(Field f) {
            this.f = f;
        }

        public String unitName(Object item) {
            try {
                Object v = f.get(item);
                return v instanceof Enum ? ((Enum<?>) v).name() : null;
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

        public String unitName(Object item) {
            try {
                Object v = m.invoke(item);
                return v instanceof Enum ? ((Enum<?>) v).name() : null;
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

        public String unitName(Object item) {
            try {
                Object v = outer.get(item);
                return v == null ? null : inner.unitName(v);
            } catch (Throwable ignored) {
                return null;
            }
        }
    }

    private static final Accessor NONE = new Accessor() {
        public String unitName(Object item) {
            return null;
        }
    };

    // Per-class accessor cache: reflection runs once per element class, not
    // once per item. ConcurrentHashMap, no global lock (hook code runs on
    // multiple threads and can re-enter class init).
    private static final ConcurrentHashMap<Class<?>, Accessor> CACHE =
            new ConcurrentHashMap<Class<?>, Accessor>();

    private ThreadsAdCheck() {
    }

    public static boolean isAdUnitName(String name) {
        if (name == null) return false;
        // Recommendation units are always organic.
        if (name.contains("NETEGO") || name.startsWith("SUGGESTED_")) return false;
        if (AD_EXACT.contains(name)) return true;
        if (name.startsWith("AD_")) return true;
        if (name.endsWith("_AD")) return true;
        return false;
    }

    public static boolean isAd(Object item) {
        if (item == null) return false;
        Accessor a = accessorFor(item.getClass());
        if (a == NONE) return false;
        return isAdUnitName(a.unitName(item));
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

    private static boolean enumTypeMentionsAds(Class<?> enumType) {
        try {
            Object[] constants = enumType.getEnumConstants();
            if (constants == null) return false;
            for (Object o : constants) {
                String n = ((Enum<?>) o).name();
                if (AD_EXACT.contains(n) || n.contains("NETEGO")
                        || n.startsWith("SUGGESTED_")) {
                    return true;
                }
            }
        } catch (Throwable ignored) {
        }
        return false;
    }
}
