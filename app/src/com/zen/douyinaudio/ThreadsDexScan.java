package com.zen.douyinaudio;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

// Minimal dex reader for runtime feature discovery (no DexKit available in
// this toolchain). Pure java.* only — no Android classes — so it is
// unit-testable on a plain JVM.
//
// v3.29: rewritten after offline analysis of the real Threads 457 dex.
// Findings that shaped this version:
//  - The dex class_data method/field index is PER-LIST (direct methods
//    restart at 0 for virtual methods; static fields restart for
//    instance fields). v3.28 accumulated across both lists, so most
//    virtual methods got wrong (too-large) indices and were skipped or
//    misattributed — that alone broke boundary discovery.
//  - The 16-dex cap truncated the scan (the APK has 20 dex; zip order is
//    lexicographic, so classes6-9.dex were never scanned on-device).
//  - No exact "Sponsored" string exists in 457 (the label comes from
//    resources), and no (int, int, List) -> non-void method exists at
//    all — the v3.28 boundary rule cannot match 457. The real feed
//    item class is a union (found via its Ad4adDictImpl field anchor);
//    its unit-type enum accessor is invoked by the feed-cache batch
//    methods, which is the new discovery signal.
//  - The permalink ads use case is an unobfuscated class
//    (PermalinkAdsUseCase); its A06-style step takes
//    (UseCase, List) -> void and validates/places ad candidates.
//
// v3.35: row-pipeline sampler discovery (diagnostics only, no
// filtering). The v3.34 cache-read sampler never fired in its 30s
// session, and the v3.33 log proved a real 157-item batch reached
// a hooked boundary (X.3Zo.A00) with zero classifier-flagged ads.
// Offline dex research (RowProbe, proper instruction-width decode)
// found the row pipeline: FeedRowPipelineUseCase.mapToFeedRows'
// combine lambda calls X.4Fz.A00 once per item; A00's params are
// (X.3zX wrapper, X.4EA state, X.3nq feed-kind enum, X.4Cz, ...)
// -> List (rows). X.3nq is the feed KIND (FOR_YOU, FOLLOWING...),
// not the unit type; the backing item's unit lives on the payload
// X.756 (field A04 : X.3AH, accessor BaI()), reached by unwrapping
// the 3zX wrapper's single field. The scanner finds the row mapper
// by shape from the lambda's invoke targets (no obfuscated name is
// hard-coded) and validates it (static + >= 4 List-returning
// siblings in its class); the hook then samples the unit via
// ThreadsAdCheck.rowUnitOf. See ThreadsHook.installRowSampler.
//
// What it reports:
//  - feedItemClass: the feed item union class (field of type
//    Ad4adDictImpl), plus its no-arg enum-returning accessor candidates.
//  - boundary: methods taking a List parameter whose code invokes the
//    feed item's unit-type accessor (ranked: FeedCache classes first).
//  - permalinkA06: the (UseCase, List) -> void step of
//    PermalinkAdsUseCase referencing "threads_permalink_" strings.
//  - legacyBoundary / legacyPermalink: the v3.28 rules, kept as a
//    fallback for older versions (fixed parser).
// The caller applies the confidence gates; this class only reports raw
// matches. Any parse problem in one dex is recorded and the scan
// continues with the next dex (fail-open).
public final class ThreadsDexScan {

    public static final class MethodRef {
        public final String className;
        public final String methodName;
        // Full prototype (descriptors), so the caller can hook with the
        // exact parameter types. Empty for legacy rules that do not need it.
        public final String[] paramDescs;
        public final String returnDesc;
        // Indices of List-typed parameters (boundary candidates).
        public final List<Integer> listArgIndices;
        // Which feed-item accessor this method invokes (boundary only).
        public final String accessorName;

        public MethodRef(String c, String m) {
            this(c, m, new String[0], "", new ArrayList<Integer>(), null);
        }

        public MethodRef(String c, String m, String[] params, String ret,
                         List<Integer> listArgs, String acc) {
            className = c;
            methodName = m;
            paramDescs = params;
            returnDesc = ret;
            listArgIndices = listArgs;
            accessorName = acc;
        }

        @Override
        public String toString() {
            StringBuilder sb = new StringBuilder();
            sb.append(className).append('.').append(methodName).append('(');
            for (int i = 0; i < paramDescs.length; i++) {
                if (i > 0) sb.append(',');
                sb.append(paramDescs[i]);
            }
            sb.append(")->").append(returnDesc);
            return sb.toString();
        }
    }

    // One merged-lambda invoke()Object candidate for the v3.39
    // restrict discovery: its check-cast target descriptors and the
    // declaring-class descriptors of its invoke targets.
    public static final class RestrictLambdaCandidate {
        public final String className;
        public final Set<String> castDescs = new HashSet<String>();
        public final List<String> invokeClassDescs = new ArrayList<String>();
        RestrictLambdaCandidate(String c) {
            className = c;
        }
    }

    public static final class Result {
        // Feed item union class (e.g. X.5eZ in 457) or null.
        public String feedItemClass;
        // No-arg enum-returning accessor candidates on the feed item class
        // (method name + enum return descriptor), e.g. A05 ()->LX/3AH;.
        public final List<MethodRef> unitTypeAccessors = new ArrayList<MethodRef>();
        // Boundary candidates: List-taking methods invoking an accessor.
        public final List<MethodRef> boundary = new ArrayList<MethodRef>();
        // Permalink A06-style step, or null.
        public MethodRef permalinkA06;
        // Media video accessors (e.g. AA8/A8G in 457), discovered by
        // shape: no-arg methods on com.instagram.feed.media.Media
        // returning List whose code references the marker string.
        // videoVersions: "video_versions" (rendition list); carousel:
        // "carousel_media" (child media list). Or null when not found.
        public String mediaVideoVersionsMethod;
        public String mediaCarouselMethod;
        // v3.36: Media dash accessor (457: A7v): no-arg String method
        // on Media whose code references "video_dash_manifest".
        // Null when not found or ambiguous (more than one match).
        public String mediaDashMethod;
        public boolean mediaDashAmbiguous;
        // Save hook discovery (v3.33): the post ... menu's Save item
        // funnels into SaveRepository; the toggle entry (void, 8
        // params, Media at index 1, boolean last) and the save
        // operation (Object, 10 params, Media at index 3, 4 Strings)
        // are found by shape so a rename across versions is
        // tolerated. mediaIdMethod is the no-arg String accessor on
        // Media whose code references "logging_info_token" (457: A7P)
        // — a stable per-post id for the 60s save dedup. The caller
        // gates on exactly one candidate per target.
        public final List<MethodRef> saveToggleCandidates = new ArrayList<MethodRef>();
        public final List<MethodRef> saveOpCandidates = new ArrayList<MethodRef>();
        // 459: Media class itself was obfuscated (X.ADo, an
        // XDTMediaDict Pando wrapper); its name is discovered from
        // the save/copy shapes below (the type at the Media slot).
        public String mediaClassName;
        public final List<MethodRef> copyLinkCandidates = new ArrayList<MethodRef>();
        // IG copy-link funnel (1.6bug14, verified unique in IG
        // 459.0.0.47.68, all in X.0R8h): static void share-link
        // dispatch methods gated at runtime on the share-target
        // enum constant COPY_LINK. Kind is in accessorName:
        // "media" = 16 params, Function0 media supplier at 13
        // (feed/clips overflow + share sheet); "reel14"/"reel15"
        // = ReelItem at 6 (story/highlight). The sibling
        // live-copy (12p) and profile-copy (14p, 6 Strings)
        // shapes deliberately do NOT match: no Media object.
        public final List<MethodRef> igCopyCandidates = new ArrayList<MethodRef>();
        public String mediaIdMethod;
        // v3.35 row-pipeline sampler (diagnostics only): the row
        // mapper the feed's mapToFeedRows pipeline calls once per
        // item (X.4Fz.A00 in 457), found by shape from the combine
        // lambda's invoke targets (static, returns List, >= 10
        // params, an enum (feed-kind) parameter). rowMapperUnitArg
        // is the index of that enum parameter (2 in 457). Null/-1
        // when discovery did not find exactly one validated
        // candidate — the sampler then does not install (fail-safe).
        public MethodRef rowMapper;
        public int rowMapperUnitArg = -1;
        // v3.36 sponsored check: class containing the method whose
        // code references "BarcelonaFeedSponsoredModelIdentifier"
        // (457: X.04Z, exactly one such method in the whole dex).
        // Null when not found or ambiguous. ThreadsHook then finds
        // the class's single static (feedItemClass)->boolean method
        // (457: A01, the app's own sponsored判定) for the classifier.
        public String sponsoredCheckClass;
        public boolean sponsoredCheckAmbiguous;
        // v3.37 cold-start row filter: helpers the mapToFeedRows
        // combine lambda itself calls to classify a row item as
        // ad/post (457: X.4DA.A00(wrapper)->Media, then
        // X.05D.A00(Media-as-Pando-tree)->wrapper and
        // X.05F.A00(wrapper)->boolean, whose code reads the
        // is_sponsored field hash 1898781796). Discovered by shape
        // from the lambda's invoke targets and validated exactly-one
        // in validateRowMapper(); all three null unless the whole
        // chain is unambiguous (fail-open: no row filtering).
        public MethodRef rowMediaExtractor;
        public MethodRef rowSponsoredWrap;
        public MethodRef rowSponsoredCheck;
        public final List<MethodRef> rowMediaExtractorCandidates =
                new ArrayList<MethodRef>();
        public final List<MethodRef> rowSponsoredWrapCandidates =
                new ArrayList<MethodRef>();
        public final List<MethodRef> rowSponsoredCheckCandidates =
                new ArrayList<MethodRef>();
        // Intermediate discovery state (pass 2): row-mapper
        // candidates with their enum-arg index, per-class counts of
        // List-returning methods, and per-method static flags, for
        // validateRowMapper(). Also the global enum descriptors
        // (filled by pass 1) used to spot the enum parameter.
        public final List<MethodRef> rowMapperCandidates =
                new ArrayList<MethodRef>();
        public final List<Integer> rowMapperCandidateUnitArgs =
                new ArrayList<Integer>();
        public final java.util.Map<String, Integer> listReturnCounts =
                new java.util.HashMap<String, Integer>();
        public final java.util.Map<String, Boolean> methodStaticFlags =
                new java.util.HashMap<String, Boolean>();
        public final Set<String> enumDescs = new HashSet<String>();
        // v3.39 post-menu restrict replacement (save audio instead).
        // Offline 457 evidence: the ... menu's restrict item is a
        // merged-lambda click handler (X.Oyv.invoke, $t=10) capturing
        // the PostActionMenuViewModel (X.9YX — the only class with
        // both SaveRepository and IntegrityDelegate fields), a
        // Context, an analytics module and the restrict state
        // (X.DKg, single boolean field, implements the menu-state
        // interface X.Qgr). It calls the restrict helper X.Dxj
        // (A01 unrestrict / A02 restrict; A03 references
        // "restrict_action/unrestrict/") directly — profile/comment/
        // DM restrict flows use other handlers and never capture
        // the view model. Discovery is shape-based and validated
        // exactly-one in validateRestrict(); all null unless the
        // whole chain is unambiguous (fail-safe: no hook).
        public String restrictLambdaClass;
        public String restrictVmClass;
        public String restrictStateClass;
        public String restrictHelperClass;
        public String restrictDismissMethod;
        // Intermediate candidates (pass 2) for validateRestrict().
        public final List<String> restrictVmCandidates =
                new ArrayList<String>();
        public final List<String> restrictHelperCandidates =
                new ArrayList<String>();
        public final List<RestrictLambdaCandidate> restrictLambdaCandidates =
                new ArrayList<RestrictLambdaCandidate>();
        public final List<String> restrictDismissCandidates =
                new ArrayList<String>();
        // Classes with exactly one field, of boolean type (menu
        // state holders), descriptor -> interface descriptors.
        public final java.util.Map<String, List<String>> singleBooleanFieldClasses =
                new java.util.HashMap<String, List<String>>();
        // Legacy v3.28 rules (fallback for older versions).
        public final List<MethodRef> legacyBoundary = new ArrayList<MethodRef>();
        public final List<MethodRef> legacyPermalink = new ArrayList<MethodRef>();
        public int dexFiles;
        public int classes;
        public int methods;
        public String error;
    }

    private static final String MARKER = "Sponsored";
    private static final String LIST_TYPE = "Ljava/util/List;";
    private static final String OBJECT_TYPE = "Ljava/lang/Object;";
    private static final String AD4AD_DICT =
            "Lcom/instagram/model/reels/netego/Ad4adDictImpl;";
    private static final String PERMALINK_CLASS =
            "com.instagram.barcelona.permalink.adsusecase.PermalinkAdsUseCase";
    private static final String PERMALINK_MARKER = "threads_permalink_";
    private static final String MEDIA_CLASS = "com.instagram.feed.media.Media";
    private static final String MEDIA_DESC = "Lcom/instagram/feed/media/Media;";
    private static final String VIDEO_VERSIONS_MARKER = "video_versions";
    private static final String CAROUSEL_MARKER = "carousel_media";
    private static final String LOGGING_TOKEN_MARKER = "logging_info_token";
    private static final String DASH_MARKER = "video_dash_manifest";
    private static final String SPONSORED_MARKER =
            "BarcelonaFeedSponsoredModelIdentifier";
    private static final String SAVE_REPO_DESC =
            "Lcom/instagram/barcelona/save/data/SaveRepository;";
    private static final String INTEGRITY_DESC =
            "Lcom/instagram/barcelona/integrity/IntegrityDelegate;";
    private static final String UNRESTRICT_MARKER =
            "restrict_action/unrestrict/";
    private static final int MAX_DEX_FILES = 64;
    private static final int ACC_STATIC = 0x0008;
    private static final int ACC_INTERFACE = 0x0200;
    private static final int ACC_ABSTRACT = 0x0400;

    private ThreadsDexScan() {
    }

    public static Result scanApk(List<String> apkPaths) {
        Result r = new Result();
        if (apkPaths == null || apkPaths.isEmpty()) {
            r.error = "no apk paths";
            return r;
        }
        // Pass 1: enum descriptors (global, cross-dex) + feed item class
        // + its enum-accessor candidates. Pass 2: boundary candidates,
        // permalink A06, legacy rules, row-mapper candidates. Then the
        // row-mapper validation (needs the full pass-2 maps).
        try {
            pass1(apkPaths, r);
        } catch (Throwable t) {
            if (r.error == null) r.error = "pass1: " + t;
        }
        try {
            pass2(apkPaths, r);
        } catch (Throwable t) {
            if (r.error == null) r.error = "pass2: " + t;
        }
        try {
            validateRowMapper(r);
        } catch (Throwable t) {
            if (r.error == null) r.error = "rowMapper: " + t;
        }
        try {
            validateRestrict(r);
        } catch (Throwable t) {
            if (r.error == null) r.error = "restrict: " + t;
        }
        return r;
    }

    // ---- pass 1 ----

    private static void pass1(List<String> apkPaths, Result r) {
        for (String path : apkPaths) {
            if (path == null) continue;
            ZipFile zf = null;
            try {
                zf = new ZipFile(new File(path));
                Enumeration<? extends ZipEntry> e = zf.entries();
                while (e.hasMoreElements()) {
                    ZipEntry ze = e.nextElement();
                    if (ze.getName() == null || !ze.getName().endsWith(".dex")) continue;
                    byte[] dex = readAll(zf.getInputStream(ze));
                    collectEnums(dex, r.enumDescs);
                }
            } catch (Throwable t) {
                if (r.error == null) r.error = "pass1 zip: " + t;
            } finally {
                closeQuietly(zf);
            }
        }
        // Second loop over the same zips: find the feed item class and
        // its no-arg enum-returning accessors (needs the global enum set).
        for (String path : apkPaths) {
            if (path == null) continue;
            ZipFile zf = null;
            try {
                zf = new ZipFile(new File(path));
                Enumeration<? extends ZipEntry> e = zf.entries();
                while (e.hasMoreElements()) {
                    ZipEntry ze = e.nextElement();
                    if (ze.getName() == null || !ze.getName().endsWith(".dex")) continue;
                    byte[] dex = readAll(zf.getInputStream(ze));
                    findFeedItem(dex, r.enumDescs, r);
                }
            } catch (Throwable t) {
                if (r.error == null) r.error = "pass1 zip: " + t;
            } finally {
                closeQuietly(zf);
            }
        }
    }

    // Collect descriptors of all enum classes in this dex.
    private static void collectEnums(byte[] b, Set<String> out) throws Exception {
        DexTables t = new DexTables(b);
        int classDefsSize = t.classDefsSize;
        for (int ci = 0; ci < classDefsSize; ci++) {
            int cOff = t.classDefsOff + ci * 32;
            int superIdx = u16(b, cOff + 8);
            if (superIdx < 0 || superIdx >= t.types.length) continue;
            if (!"Ljava/lang/Enum;".equals(t.types[superIdx])) continue;
            int classIdx = u16(b, cOff);
            out.add(t.types[classIdx]);
        }
    }

    // Find the feed item union class (field of type Ad4adDictImpl) and its
    // no-arg methods returning an enum type.
    private static void findFeedItem(byte[] b, Set<String> enumDescs, Result r)
            throws Exception {
        DexTables t = new DexTables(b);
        for (int ci = 0; ci < t.classDefsSize; ci++) {
            int cOff = t.classDefsOff + ci * 32;
            int accessFlags = u32(b, cOff + 4);
            if ((accessFlags & ACC_INTERFACE) != 0) continue;
            int classDataOff = u32(b, cOff + 24);
            if (classDataOff == 0) continue;
            int classIdx = u16(b, cOff);
            String classDesc = t.types[classIdx];
            ClassData cd = parseClassData(b, classDataOff, t);
            boolean anchor = false;
            for (FieldRec f : cd.fields) {
                if (f.fieldIdx < t.fieldTypes.length
                        && AD4AD_DICT.equals(t.fieldTypes[f.fieldIdx])) {
                    anchor = true;
                    break;
                }
            }
            if (!anchor) continue;
            if (r.feedItemClass == null) {
                r.feedItemClass = descriptorToClass(classDesc);
            }
            for (MethodRec m : cd.methods) {
                if (m.methodIdx < 0 || m.methodIdx >= t.methodNames.length) continue;
                int protoIdx = t.methodProtos[m.methodIdx];
                if (protoIdx < 0 || protoIdx >= t.protoParams.length) continue;
                if (t.protoParams[protoIdx].length != 0) continue;
                String ret = t.protoReturn[protoIdx];
                if (!enumDescs.contains(ret)) continue;
                String name = t.methodNames[m.methodIdx];
                boolean dup = false;
                for (MethodRef e : r.unitTypeAccessors) {
                    if (e.methodName.equals(name) && e.returnDesc.equals(ret)) {
                        dup = true;
                        break;
                    }
                }
                if (!dup) {
                    r.unitTypeAccessors.add(new MethodRef(
                            descriptorToClass(classDesc), name,
                            new String[0], ret, new ArrayList<Integer>(), null));
                }
            }
        }
    }

    // ---- pass 2 ----

    private static void pass2(List<String> apkPaths, Result r) {
        for (String path : apkPaths) {
            if (path == null) continue;
            ZipFile zf = null;
            try {
                zf = new ZipFile(new File(path));
                Enumeration<? extends ZipEntry> e = zf.entries();
                while (e.hasMoreElements()) {
                    ZipEntry ze = e.nextElement();
                    if (ze.getName() == null || !ze.getName().endsWith(".dex")) continue;
                    if (r.dexFiles >= MAX_DEX_FILES) break;
                    byte[] dex = readAll(zf.getInputStream(ze));
                    r.dexFiles++;
                    try {
                        parseDex(dex, r);
                    } catch (Throwable t) {
                        if (r.error == null) r.error = "dex parse: " + t;
                    }
                }
            } catch (Throwable t) {
                if (r.error == null) r.error = String.valueOf(t);
            } finally {
                closeQuietly(zf);
            }
        }
    }

    private static void parseDex(byte[] b, Result r) throws Exception {
        DexTables t = new DexTables(b);
        // Accessor method indices in THIS dex (method ids are per-dex).
        Set<Integer> accessorIdxs = new HashSet<Integer>();
        // Map accessor name -> method idx (for per-candidate attribution).
        java.util.Map<String, Integer> accessorByName =
                new java.util.HashMap<String, Integer>();
        if (r.feedItemClass != null) {
            String feedDesc = "L" + r.feedItemClass.replace('.', '/') + ";";
            for (MethodRef acc : r.unitTypeAccessors) {
                for (int i = 0; i < t.methodNames.length; i++) {
                    if (!t.methodClasses[i].equals(feedDesc)) continue;
                    if (!t.methodNames[i].equals(acc.methodName)) continue;
                    int pi = t.methodProtos[i];
                    if (pi < 0 || pi >= t.protoParams.length) continue;
                    if (t.protoParams[pi].length != 0) continue;
                    if (!t.protoReturn[pi].equals(acc.returnDesc)) continue;
                    accessorIdxs.add(i);
                    accessorByName.put(acc.methodName, i);
                }
            }
        }
        int sponsoredIdx = -1;
        int videoVersionsIdx = -1;
        int carouselIdx = -1;
        int loggingTokenIdx = -1;
        int dashIdx = -1;
        int sponsoredMarkerIdx = -1;
        int unrestrictIdx = -1;
        for (int i = 0; i < t.strings.length; i++) {
            if (MARKER.equals(t.strings[i])) {
                sponsoredIdx = i;
            }
            if (VIDEO_VERSIONS_MARKER.equals(t.strings[i])) {
                videoVersionsIdx = i;
            }
            if (CAROUSEL_MARKER.equals(t.strings[i])) {
                carouselIdx = i;
            }
            if (LOGGING_TOKEN_MARKER.equals(t.strings[i])) {
                loggingTokenIdx = i;
            }
            if (DASH_MARKER.equals(t.strings[i])) {
                dashIdx = i;
            }
            if (t.strings[i] != null && t.strings[i].contains(SPONSORED_MARKER)) {
                sponsoredMarkerIdx = i;
            }
            if (UNRESTRICT_MARKER.equals(t.strings[i])) {
                unrestrictIdx = i;
            }
        }
        for (int ci = 0; ci < t.classDefsSize; ci++) {
            int cOff = t.classDefsOff + ci * 32;
            int classIdx = u16(b, cOff);
            int accessFlags = u32(b, cOff + 4);
            if ((accessFlags & ACC_INTERFACE) != 0) continue;
            int classDataOff = u32(b, cOff + 24);
            if (classDataOff == 0) continue;
            r.classes++;
            String classDesc = t.types[classIdx];
            String className = descriptorToClass(classDesc);
            ClassData cd = parseClassData(b, classDataOff, t);
            // v3.39 restrict discovery, per-class shapes (see Result):
            // view-model candidate (SaveRepository + IntegrityDelegate
            // fields), single-boolean-field state holders, and the
            // merged-lambda shape (int discriminator + >= 2 Object
            // capture fields) for invoke()Object candidates below.
            boolean hasSaveRepoField = false;
            boolean hasIntegrityField = false;
            boolean hasIntField = false;
            int objectFields = 0;
            for (FieldRec f : cd.fields) {
                if (f.fieldIdx < 0 || f.fieldIdx >= t.fieldTypes.length) continue;
                String ft = t.fieldTypes[f.fieldIdx];
                if (SAVE_REPO_DESC.equals(ft)) hasSaveRepoField = true;
                else if (INTEGRITY_DESC.equals(ft)) hasIntegrityField = true;
                else if ("I".equals(ft)) hasIntField = true;
                else if (OBJECT_TYPE.equals(ft)) objectFields++;
            }
            boolean isVmCandidate = hasSaveRepoField && hasIntegrityField;
            if (isVmCandidate
                    && !r.restrictVmCandidates.contains(className)) {
                r.restrictVmCandidates.add(className);
            }
            if (cd.fields.size() == 1) {
                FieldRec f0 = cd.fields.get(0);
                if (f0.fieldIdx >= 0 && f0.fieldIdx < t.fieldTypes.length
                        && "Z".equals(t.fieldTypes[f0.fieldIdx])) {
                    List<String> ifaces = new ArrayList<String>();
                    int ifOff = u32(b, cOff + 12);
                    if (ifOff != 0 && ifOff + 4 <= b.length) {
                        int n = u32(b, ifOff);
                        for (int j = 0; j < n && ifOff + 6 + j * 2 <= b.length; j++) {
                            int ti = u16(b, ifOff + 4 + j * 2);
                            if (ti < t.types.length) ifaces.add(t.types[ti]);
                        }
                    }
                    r.singleBooleanFieldClasses.put(classDesc, ifaces);
                }
            }
            boolean mergedLambdaShape = hasIntField && objectFields >= 2;
            // 459 IG: Media parser shape. The Media dict parser's
            // unsafeParseFromJson references all four field markers;
            // its sibling field-writer methods take
            // (reader, MediaDict, int) -> void. The most frequent
            // middle type is the obfuscated Media class (IG 459:
            // parser X.08sd -> X.09am; Threads 459: X.A7o -> X.ADo).
            int parserMarkers = 0;
            java.util.Map<String, Integer> parserCand =
                    new java.util.HashMap<String, Integer>();
            for (MethodRec m : cd.methods) {
                if (m.methodIdx < 0 || m.methodIdx >= t.methodNames.length) continue;
                r.methods++;
                int protoIdx = t.methodProtos[m.methodIdx];
                if (protoIdx < 0 || protoIdx >= t.protoParams.length) continue;
                String[] params = t.protoParams[protoIdx];
                String ret = t.protoReturn[protoIdx];
                boolean isStatic = (m.access & ACC_STATIC) != 0;
                boolean isAbstract = (m.access & ACC_ABSTRACT) != 0;
                String name = t.methodNames[m.methodIdx];
                if (isAbstract || m.codeOff == 0) continue;
                if ("unsafeParseFromJson".equals(name)) {
                    if (videoVersionsIdx >= 0 && codeReferencesString(
                            b, m.codeOff, videoVersionsIdx)) parserMarkers++;
                    if (carouselIdx >= 0 && codeReferencesString(
                            b, m.codeOff, carouselIdx)) parserMarkers++;
                    if (dashIdx >= 0 && codeReferencesString(
                            b, m.codeOff, dashIdx)) parserMarkers++;
                    if (loggingTokenIdx >= 0 && codeReferencesString(
                            b, m.codeOff, loggingTokenIdx)) parserMarkers++;
                }
                if ("V".equals(ret) && params.length == 3
                        && params[0].startsWith("L")
                        && params[1].startsWith("LX/")
                        && "I".equals(params[2])) {
                    Integer c = parserCand.get(params[1]);
                    parserCand.put(params[1],
                            Integer.valueOf(c == null ? 1 : c + 1));
                }
                // v3.35: validation data for the row-mapper
                // candidates — per-class count of List-returning
                // methods, and the static flag of each such method.
                if (LIST_TYPE.equals(ret)) {
                    Integer c = r.listReturnCounts.get(classDesc);
                    r.listReturnCounts.put(classDesc,
                            c == null ? 1 : c + 1);
                    r.methodStaticFlags.put(
                            methodKey(classDesc, name, params, ret),
                            Boolean.valueOf(isStatic));
                }
                // v3.35: row-mapper candidates. The combine lambda of
                // FeedRowPipelineUseCase.mapToFeedRows invokes the row
                // mapper once per feed item (X.4Fz.A00 in 457). Find
                // its invoke targets (proper instruction-width walk —
                // the naive per-unit scan misreads operands as
                // opcodes) and keep the ones with the row-mapper
                // shape: static, returns List, >= 10 params, first
                // param an object type, one later param an enum type
                // (the feed-kind parameter). The class name is an
                // unobfuscated Kotlin-generated name; no obfuscated
                // method or class name is hard-coded.
                if (className.contains("FeedRowPipelineUseCase")
                        && className.contains("mapToFeedRows")
                        && className.contains("combine")
                        && "invokeSuspend".equals(name)) {
                    collectRowMapperCandidates(b, m.codeOff, t, r);
                }
                // Media video accessors: no-arg methods on Media
                // returning List whose code references the marker string.
                // (457: AA8 references "video_versions", A8G
                // "carousel_media".)
                if (MEDIA_CLASS.equals(className) && params.length == 0
                        && LIST_TYPE.equals(ret)) {
                    if (r.mediaVideoVersionsMethod == null && videoVersionsIdx >= 0
                            && codeReferencesString(b, m.codeOff, videoVersionsIdx)) {
                        r.mediaVideoVersionsMethod = name;
                    }
                    if (r.mediaCarouselMethod == null && carouselIdx >= 0
                            && codeReferencesString(b, m.codeOff, carouselIdx)) {
                        r.mediaCarouselMethod = name;
                    }
                }
                // Save hook shapes (v3.33). Toggle entry: instance,
                // void, 8 params, Media at 1, boolean last, 3 Strings
                // at 4-6. Save operation: instance, Object, 10 params,
                // Media at 3, 4 Strings at 5-8. The 9-param static
                // unsave op must NOT match either (wrong count/static).
                // Media id accessor: no-arg String method on Media
                // whose code references "logging_info_token" (457:
                // A7P; the only such method on Media).
                if (MEDIA_CLASS.equals(className) && params.length == 0
                        && "Ljava/lang/String;".equals(ret) && loggingTokenIdx >= 0
                        && codeReferencesString(b, m.codeOff, loggingTokenIdx)) {
                    if (r.mediaIdMethod == null) r.mediaIdMethod = name;
                }
                // Dash manifest accessor (v3.36): same shape, marker
                // "video_dash_manifest" (457: A7v, the only match).
                // Ambiguity (a second distinct name) disables it.
                if (MEDIA_CLASS.equals(className) && params.length == 0
                        && "Ljava/lang/String;".equals(ret) && dashIdx >= 0
                        && codeReferencesString(b, m.codeOff, dashIdx)) {
                    if (r.mediaDashMethod == null && !r.mediaDashAmbiguous) {
                        r.mediaDashMethod = name;
                    } else if (!name.equals(r.mediaDashMethod)) {
                        r.mediaDashMethod = null;
                        r.mediaDashAmbiguous = true;
                    }
                }
                if (!isStatic && "V".equals(ret) && params.length == 8
                        && params[1].startsWith("L") && "Z".equals(params[7])
                        && "Ljava/lang/String;".equals(params[4])
                        && "Ljava/lang/String;".equals(params[5])
                        && "Ljava/lang/String;".equals(params[6])
                        && params[0].startsWith("L") && params[2].startsWith("L")
                        && params[3].startsWith("L")
                        && className.endsWith("SaveRepository")) {
                    r.saveToggleCandidates.add(new MethodRef(className, name,
                            params, ret, new ArrayList<Integer>(), null));
                    if (r.mediaClassName == null) {
                        r.mediaClassName = descriptorToClass(params[1]);
                    }
                }
                if (!isStatic && OBJECT_TYPE.equals(ret) && params.length == 10
                        && params[3].startsWith("L")
                        && "Ljava/lang/String;".equals(params[5])
                        && "Ljava/lang/String;".equals(params[6])
                        && "Ljava/lang/String;".equals(params[7])
                        && "Ljava/lang/String;".equals(params[8])
                        && params[4].startsWith("L") && params[9].startsWith("L")
                        && className.endsWith("SaveRepository")) {
                    r.saveOpCandidates.add(new MethodRef(className, name,
                            params, ret, new ArrayList<Integer>(), null));
                    if (r.mediaClassName == null) {
                        r.mediaClassName = descriptorToClass(params[3]);
                    }
                }
                // Copy-link use case (459 shape, same as 457):
                // instance Object, 15 params, Context at 0, Media
                // at 2, Integer at 5, 5 Strings at 6-10, 3 booleans
                // last. Class name unobfuscated.
                if (!isStatic && OBJECT_TYPE.equals(ret) && params.length == 15
                        && "Landroid/content/Context;".equals(params[0])
                        && params[2].startsWith("L")
                        && "Ljava/lang/Integer;".equals(params[5])
                        && "Ljava/lang/String;".equals(params[6])
                        && "Ljava/lang/String;".equals(params[10])
                        && "Z".equals(params[12]) && "Z".equals(params[14])
                        && className.endsWith("CopyToClipboardUseCase")) {
                    r.copyLinkCandidates.add(new MethodRef(className, name,
                            params, ret, new ArrayList<Integer>(), null));
                    if (r.mediaClassName == null) {
                        r.mediaClassName = descriptorToClass(params[2]);
                    }
                }
                // IG copy-link funnel shapes (1.6bug14). Each
                // shape matched exactly once in IG 459 (32 dex).
                if (isStatic && "V".equals(ret)
                        && "Landroid/app/Activity;".equals(params.length > 0 ? params[0] : "")
                        && params.length >= 14
                        && "Landroidx/loader/app/LoaderManager;".equals(params[2])
                        && "Lcom/instagram/common/session/UserSession;".equals(params[4])) {
                    String igKind = null;
                    if (params.length == 16
                            && "Ljava/lang/Long;".equals(params[9])
                            && "Ljava/lang/Runnable;".equals(params[10])
                            && "Ljava/lang/String;".equals(params[11])
                            && "Ljava/lang/String;".equals(params[12])
                            && "Lkotlin/jvm/functions/Function0;".equals(params[13])
                            && "Z".equals(params[14]) && "Z".equals(params[15])) {
                        igKind = "media";
                    } else if (params.length == 14
                            && "Lcom/instagram/model/reels/ReelItem;".equals(params[6])
                            && "Ljava/lang/Runnable;".equals(params[9])
                            && "Ljava/lang/String;".equals(params[10])
                            && "Ljava/lang/String;".equals(params[11])
                            && "Z".equals(params[12]) && "Z".equals(params[13])) {
                        igKind = "reel14";
                    } else if (params.length == 15
                            && "Lcom/instagram/model/reels/ReelItem;".equals(params[6])
                            && "Ljava/lang/Runnable;".equals(params[8])
                            && "Ljava/lang/String;".equals(params[9])
                            && "Ljava/lang/String;".equals(params[10])
                            && "Ljava/lang/String;".equals(params[11])
                            && "Ljava/lang/String;".equals(params[12])
                            && "Z".equals(params[13]) && "Z".equals(params[14])) {
                        igKind = "reel15";
                    }
                    if (igKind != null) {
                        r.igCopyCandidates.add(new MethodRef(className, name,
                                params, ret, new ArrayList<Integer>(), igKind));
                    }
                }
                // Sponsored-check class (v3.36): the class whose
                // method references the sponsored identifier string.
                if (sponsoredMarkerIdx >= 0
                        && codeReferencesString(b, m.codeOff, sponsoredMarkerIdx)) {
                    if (r.sponsoredCheckClass == null
                            && !r.sponsoredCheckAmbiguous) {
                        r.sponsoredCheckClass = className;
                    } else if (!className.equals(r.sponsoredCheckClass)) {
                        r.sponsoredCheckClass = null;
                        r.sponsoredCheckAmbiguous = true;
                    }
                }
                // Restrict helper (v3.39): the class whose method
                // references "restrict_action/unrestrict/" (457:
                // X.Dxj.A03, the only such method in the dex).
                if (unrestrictIdx >= 0
                        && codeReferencesString(b, m.codeOff, unrestrictIdx)
                        && !r.restrictHelperCandidates.contains(className)) {
                    r.restrictHelperCandidates.add(className);
                }
                // Restrict lambda candidate (v3.39): merged-lambda
                // invoke()Object — record check-cast targets and
                // invoke declaring classes for validateRestrict().
                if (mergedLambdaShape && "invoke".equals(name)
                        && params.length == 0 && OBJECT_TYPE.equals(ret)) {
                    collectRestrictLambdaCandidate(b, m.codeOff, t,
                            className, r);
                }
                // Menu dismiss (v3.39): the view-model method that
                // invokes the SaveRepository toggle (the Save click
                // handler) also invokes the sheet-dismiss method on
                // itself (457: A1v -> A1u, its only own-class
                // ()->void invoke). Collect those names.
                if (isVmCandidate) {
                    collectDismissCandidates(b, m.codeOff, t, classDesc, r);
                }
                // Permalink A06: static (PermalinkAdsUseCase, List) ->
                // void whose code references a "threads_permalink_" string.
                if (r.permalinkA06 == null
                        && (PERMALINK_CLASS.equals(className)
                            || className.contains("PermalinkAds"))
                        && isStatic && "V".equals(ret) && params.length == 2
                        && params[0].equals(classDesc)
                        && LIST_TYPE.equals(params[1])
                        && codeReferencesPrefix(b, m.codeOff, t, PERMALINK_MARKER)) {
                    List<Integer> la = new ArrayList<Integer>();
                    la.add(1);
                    r.permalinkA06 = new MethodRef(className, name, params, ret, la, null);
                }
                // Legacy permalink shape: static (OwnClass) -> Object.
                if (isStatic && OBJECT_TYPE.equals(ret) && params.length == 1
                        && params[0].equals(classDesc)) {
                    r.legacyPermalink.add(new MethodRef(className, name));
                    continue;
                }
                // Legacy boundary shape: (int, int, List) -> non-void,
                // code references the "Sponsored" string.
                if (sponsoredIdx >= 0 && params.length == 3
                        && "I".equals(params[0]) && "I".equals(params[1])
                        && LIST_TYPE.equals(params[2]) && !"V".equals(ret)
                        && codeReferencesString(b, m.codeOff, sponsoredIdx)) {
                    r.legacyBoundary.add(new MethodRef(className, name));
                }
                // Boundary candidates: takes a List parameter and invokes
                // the feed item's unit-type accessor.
                if (!accessorIdxs.isEmpty()) {
                    List<Integer> listArgs = new ArrayList<Integer>();
                    for (int j = 0; j < params.length; j++) {
                        if (LIST_TYPE.equals(params[j])) listArgs.add(j);
                    }
                    if (!listArgs.isEmpty()) {
                        String hit = codeInvokes(b, m.codeOff, accessorIdxs,
                                accessorByName);
                        if (hit != null) {
                            r.boundary.add(new MethodRef(className, name,
                                    params, ret, listArgs, hit));
                        }
                    }
                }
            }
            if (parserMarkers >= 4 && r.mediaClassName == null) {
                String best = null;
                int bestCount = 0;
                for (java.util.Map.Entry<String, Integer> e
                        : parserCand.entrySet()) {
                    if (e.getValue().intValue() > bestCount) {
                        bestCount = e.getValue().intValue();
                        best = e.getKey();
                    }
                }
                if (best != null && bestCount >= 3) {
                    r.mediaClassName = descriptorToClass(best);
                }
            }
        }
    }

    // ---- v3.35 row-mapper discovery ----

    // Walk the combine lambda's invokeSuspend code and collect the
    // invoke targets with the row-mapper shape (see parseDex).
    private static void collectRowMapperCandidates(byte[] b, int codeOff,
                                                   DexTables t, Result r) {
        for (int tidx : codeInvokeTargets(b, codeOff)) {
            if (tidx < 0 || tidx >= t.methodNames.length) continue;
            String tClass = t.methodClasses[tidx];
            String tName = t.methodNames[tidx];
            int tProto = t.methodProtos[tidx];
            if (tProto < 0 || tProto >= t.protoParams.length) continue;
            String[] tParams = t.protoParams[tProto];
            String tRet = t.protoReturn[tProto];
            // v3.37: also collect the lambda's ad/post helpers by
            // shape (validated later against the chosen row mapper):
            // extractor (wrapper)->Media; wrap (tree)->model;
            // check (model)->boolean. No obfuscated name is used.
            if (tParams.length == 1 && tParams[0].startsWith("L")) {
                MethodRef cand = new MethodRef(descriptorToClass(tClass),
                        tName, tParams, tRet,
                        new ArrayList<Integer>(), null);
                if (MEDIA_DESC.equals(tRet)) {
                    addUnique(r.rowMediaExtractorCandidates, cand);
                } else if ("Z".equals(tRet)) {
                    addUnique(r.rowSponsoredCheckCandidates, cand);
                } else if (tRet.startsWith("L")) {
                    addUnique(r.rowSponsoredWrapCandidates, cand);
                }
            }
            if (!LIST_TYPE.equals(tRet) || tParams.length < 10) continue;
            if (!tParams[0].startsWith("L")) continue;
            int unitArg = -1;
            for (int j = 1; j < tParams.length; j++) {
                if (r.enumDescs.contains(tParams[j])) {
                    unitArg = j;
                    break;
                }
            }
            if (unitArg < 0) continue;
            MethodRef cand = new MethodRef(descriptorToClass(tClass), tName,
                    tParams, tRet, new ArrayList<Integer>(), null);
            boolean dup = false;
            for (MethodRef e : r.rowMapperCandidates) {
                if (e.toString().equals(cand.toString())) {
                    dup = true;
                    break;
                }
            }
            if (!dup) {
                r.rowMapperCandidates.add(cand);
                r.rowMapperCandidateUnitArgs.add(Integer.valueOf(unitArg));
            }
        }
    }

    private static void addUnique(List<MethodRef> list, MethodRef cand) {
        for (MethodRef e : list) {
            if (e.toString().equals(cand.toString())) return;
        }
        list.add(cand);
    }

    // Pick the row mapper from the combine-lambda candidates.
    // Validated: static, and its declaring class has >= 4
    // List-returning methods (the A00-A0C sibling family in 457).
    // Exactly one must pass; otherwise no row sampler installs
    // (fail-safe — an ambiguous or missing mapper is not guessed).
    private static void validateRowMapper(Result r) {
        MethodRef chosen = null;
        int chosenUnitArg = -1;
        for (int i = 0; i < r.rowMapperCandidates.size(); i++) {
            MethodRef c = r.rowMapperCandidates.get(i);
            String classDesc = "L" + c.className.replace('.', '/') + ";";
            Boolean st = r.methodStaticFlags.get(methodKey(
                    classDesc, c.methodName, c.paramDescs, c.returnDesc));
            if (st == null || !st.booleanValue()) continue;
            Integer n = r.listReturnCounts.get(classDesc);
            if (n == null || n.intValue() < 4) continue;
            if (chosen != null) {
                r.rowMapper = null;
                r.rowMapperUnitArg = -1;
                return;
            }
            chosen = c;
            chosenUnitArg = r.rowMapperCandidateUnitArgs.get(i).intValue();
        }
        r.rowMapper = chosen;
        r.rowMapperUnitArg = chosenUnitArg;
        validateRowSponsoredChain(r);
    }

    // v3.37: validate the lambda's ad/post helper chain against the
    // chosen row mapper. Extractor: exactly one candidate whose sole
    // parameter is the row mapper's arg0 (wrapper) type and which
    // returns Media. Wrap/check: exactly one pair where the wrap's
    // return type is the check's sole parameter type (457:
    // X.05D.A00(LX/5xZ;)->LX/05E; + X.05F.A00(LX/05E;)->boolean; the
    // other single-param object-returning lambda target,
    // X.4mE.A00(Media)->LX/4mI;, has no matching boolean check).
    // Anything ambiguous leaves all three null (fail-open). Static
    // flags and Media assignability are re-checked at install time
    // in ThreadsHook via reflection.
    // Platform targets of the lambda (List.contains, String.equals,
    // Function1.invoke, ...) match the helper shapes but are never
    // the app's ad/post chain.
    private static boolean isPlatformClass(String className) {
        return className.startsWith("java.")
                || className.startsWith("javax.")
                || className.startsWith("kotlin.")
                || className.startsWith("android.");
    }

    private static void validateRowSponsoredChain(Result r) {
        r.rowMediaExtractor = null;
        r.rowSponsoredWrap = null;
        r.rowSponsoredCheck = null;
        if (r.rowMapper == null || r.rowMapper.paramDescs.length == 0) {
            return;
        }
        String wrapperDesc = r.rowMapper.paramDescs[0];
        MethodRef extractor = null;
        java.util.List<MethodRef> extPool =
                new ArrayList<MethodRef>(r.rowMediaExtractorCandidates);
        // 459: Media return type is obfuscated, so the extractor
        // lands in the wrap pool; pick it out by wrapper param and
        // a non-String/List app return type.
        extPool.addAll(r.rowSponsoredWrapCandidates);
        for (MethodRef c : extPool) {
            if (isPlatformClass(c.className)) continue;
            if (c.paramDescs.length != 1
                    || !wrapperDesc.equals(c.paramDescs[0])) continue;
            if (!c.returnDesc.startsWith("L")
                    || "Ljava/lang/String;".equals(c.returnDesc)
                    || LIST_TYPE.equals(c.returnDesc)) continue;
            if (extractor != null
                    && !extractor.toString().equals(c.toString())) return;
            extractor = c;
        }
        if (extractor == null) return;
        MethodRef wrap = null;
        MethodRef check = null;
        for (MethodRef w : r.rowSponsoredWrapCandidates) {
            if (isPlatformClass(w.className)) continue;
            // The wrap consumes the Media's Pando-tree interface, not
            // Media itself (that shape is the analytics helper).
            if (MEDIA_DESC.equals(w.paramDescs[0])) continue;
            if (wrapperDesc.equals(w.paramDescs[0])) continue;
            for (MethodRef c : r.rowSponsoredCheckCandidates) {
                if (isPlatformClass(c.className)) continue;
                if (!w.returnDesc.equals(c.paramDescs[0])) continue;
                if (wrap != null) return;
                wrap = w;
                check = c;
            }
        }
        if (wrap == null) return;
        r.rowMediaExtractor = extractor;
        r.rowSponsoredWrap = wrap;
        r.rowSponsoredCheck = check;
    }

    // ---- v3.39 restrict discovery ----

    // Width-walk one code item collecting check-cast target
    // descriptors (op 0x1f) and invoke target method indices.
    // Returns invoke indices; casts go into castsOut when non-null.
    private static List<Integer> codeCastsAndInvokes(byte[] b, int codeOff,
                                                     DexTables t,
                                                     Set<String> castsOut) {
        List<Integer> invokes = new ArrayList<Integer>();
        try {
            int insnsSize = u32(b, codeOff + 12);
            int insnsOff = codeOff + 16;
            if (insnsSize <= 0 || insnsSize > 1000000) return invokes;
            if (insnsOff + insnsSize * 2 > b.length) return invokes;
            int i = 0;
            while (i < insnsSize) {
                int unit = u16(b, insnsOff + i * 2);
                int op = unit & 0xff;
                int w = insnWidth(op);
                if (w <= 0) w = 1;
                if (i + 1 < insnsSize) {
                    int ref = u16(b, insnsOff + (i + 1) * 2);
                    if ((op >= 0x6e && op <= 0x72)
                            || (op >= 0x74 && op <= 0x78) || op == 0xfa) {
                        if (ref < t.methodNames.length) {
                            invokes.add(Integer.valueOf(ref));
                        }
                    } else if (op == 0x1f && castsOut != null
                            && ref < t.types.length) {
                        castsOut.add(t.types[ref]);
                    }
                }
                i += w;
            }
        } catch (Throwable ignored) {
        }
        return invokes;
    }

    private static void collectRestrictLambdaCandidate(byte[] b, int codeOff,
                                                       DexTables t,
                                                       String className,
                                                       Result r) {
        RestrictLambdaCandidate cand = new RestrictLambdaCandidate(className);
        for (int tidx : codeCastsAndInvokes(b, codeOff, t, cand.castDescs)) {
            cand.invokeClassDescs.add(t.methodClasses[tidx]);
        }
        r.restrictLambdaCandidates.add(cand);
    }

    // If this view-model method invokes the SaveRepository toggle
    // shape (void, 8 params, Media at 1, boolean last, 3 Strings —
    // the v3.33 save shape), record its own-class ()->void invoke
    // names as dismiss candidates.
    private static void collectDismissCandidates(byte[] b, int codeOff,
                                                 DexTables t,
                                                 String vmDesc, Result r) {
        List<Integer> invokes = codeCastsAndInvokes(b, codeOff, t, null);
        boolean callsSaveToggle = false;
        for (int tidx : invokes) {
            if (!SAVE_REPO_DESC.equals(t.methodClasses[tidx])) continue;
            int pi = t.methodProtos[tidx];
            if (pi < 0 || pi >= t.protoParams.length) continue;
            String[] p = t.protoParams[pi];
            if ("V".equals(t.protoReturn[pi]) && p.length == 8
                    && MEDIA_DESC.equals(p[1]) && "Z".equals(p[7])
                    && "Ljava/lang/String;".equals(p[4])
                    && "Ljava/lang/String;".equals(p[5])
                    && "Ljava/lang/String;".equals(p[6])) {
                callsSaveToggle = true;
                break;
            }
        }
        if (!callsSaveToggle) return;
        for (int tidx : invokes) {
            if (!vmDesc.equals(t.methodClasses[tidx])) continue;
            int pi = t.methodProtos[tidx];
            if (pi < 0 || pi >= t.protoParams.length) continue;
            if (t.protoParams[pi].length == 0
                    && "V".equals(t.protoReturn[pi])
                    && !r.restrictDismissCandidates.contains(t.methodNames[tidx])) {
                r.restrictDismissCandidates.add(t.methodNames[tidx]);
            }
        }
    }

    // Exactly-one validation for the v3.39 restrict chain (see
    // Result). Any ambiguity leaves everything null (fail-safe).
    private static void validateRestrict(Result r) {
        r.restrictLambdaClass = null;
        r.restrictVmClass = null;
        r.restrictStateClass = null;
        r.restrictHelperClass = null;
        r.restrictDismissMethod = null;
        if (r.restrictVmCandidates.size() != 1) return;
        if (r.restrictHelperCandidates.size() != 1) return;
        String vmClass = r.restrictVmCandidates.get(0);
        String helperClass = r.restrictHelperCandidates.get(0);
        String vmDesc = "L" + vmClass.replace('.', '/') + ";";
        String helperDesc = "L" + helperClass.replace('.', '/') + ";";
        RestrictLambdaCandidate chosen = null;
        for (RestrictLambdaCandidate c : r.restrictLambdaCandidates) {
            if (!c.castDescs.contains(vmDesc)) continue;
            int helperInvokes = 0;
            for (String d : c.invokeClassDescs) {
                if (helperDesc.equals(d)) helperInvokes++;
            }
            if (helperInvokes < 2) continue;
            if (chosen != null) return;
            chosen = c;
        }
        if (chosen == null) return;
        // State holder: a check-cast target with exactly one boolean
        // field that implements another check-cast target (the
        // menu-state interface). Exactly one.
        String stateDesc = null;
        for (String cast : chosen.castDescs) {
            List<String> ifaces = r.singleBooleanFieldClasses.get(cast);
            if (ifaces == null) continue;
            boolean implementsCast = false;
            for (String iface : ifaces) {
                if (chosen.castDescs.contains(iface)) {
                    implementsCast = true;
                    break;
                }
            }
            if (!implementsCast) continue;
            if (stateDesc != null) return;
            stateDesc = cast;
        }
        if (stateDesc == null) return;
        r.restrictLambdaClass = chosen.className;
        r.restrictVmClass = vmClass;
        r.restrictStateClass = descriptorToClass(stateDesc);
        r.restrictHelperClass = helperClass;
        if (r.restrictDismissCandidates.size() == 1) {
            r.restrictDismissMethod = r.restrictDismissCandidates.get(0);
        }
    }

    private static String methodKey(String classDesc, String name,
                                    String[] params, String ret) {
        StringBuilder sb = new StringBuilder();
        sb.append(classDesc).append('.').append(name).append('(');
        for (int i = 0; i < params.length; i++) {
            if (i > 0) sb.append(',');
            sb.append(params[i]);
        }
        sb.append(")->").append(ret);
        return sb.toString();
    }

    // Dalvik instruction widths (same table as the offline
    // FeedProbe). The naive "every 16-bit unit is an opcode" scan
    // misreads operand units as invoke opcodes (v3.28 bug class);
    // the row-mapper discovery needs exact invoke targets, so the
    // code is walked instruction by instruction.
    private static int insnWidth(int op) {
        switch (op) {
            case 0x02: case 0x05: case 0x08: case 0x13: case 0x15: case 0x16:
            case 0x19: case 0x1a: case 0x1c: case 0x1f: case 0x20: case 0x22:
            case 0x23: case 0x29: case 0x2d: case 0x2e: case 0x2f: case 0x30:
            case 0x31: case 0x32: case 0x33: case 0x34: case 0x35: case 0x36:
            case 0x37: case 0x38: case 0x39: case 0x3a: case 0x3b: case 0x3c:
            case 0x3d: case 0x44: case 0x45: case 0x46: case 0x47: case 0x48:
            case 0x49: case 0x4a: case 0x4b: case 0x4c: case 0x4d: case 0x4e:
            case 0x4f: case 0x50: case 0x51: case 0x52: case 0x53: case 0x54:
            case 0x55: case 0x56: case 0x57: case 0x58: case 0x59: case 0x5a:
            case 0x5b: case 0x5c: case 0x5d: case 0x5e: case 0x5f: case 0x60:
            case 0x61: case 0x62: case 0x63: case 0x64: case 0x65: case 0x66:
            case 0x67: case 0x68: case 0x69: case 0x6a: case 0x6b: case 0x6c:
            case 0x6d: case 0x90: case 0x91: case 0x92: case 0x93: case 0x94:
            case 0x95: case 0x96: case 0x97: case 0x98: case 0x99: case 0x9a:
            case 0x9b: case 0x9c: case 0x9d: case 0x9e: case 0x9f: case 0xa0:
            case 0xa1: case 0xa2: case 0xa3: case 0xa4: case 0xa5: case 0xa6:
            case 0xa7: case 0xa8: case 0xa9: case 0xaa: case 0xab: case 0xac:
            case 0xad: case 0xae: case 0xaf: case 0xd0: case 0xd1: case 0xd2:
            case 0xd3: case 0xd4: case 0xd5: case 0xd6: case 0xd7: case 0xd8:
            case 0xd9: case 0xda: case 0xdb: case 0xdc: case 0xdd: case 0xde:
            case 0xdf: case 0xe0: case 0xe1: case 0xe2: case 0xfd: case 0xfe:
                return 2;
            case 0x03: case 0x06: case 0x09: case 0x14: case 0x17: case 0x1b:
            case 0x24: case 0x25: case 0x26: case 0x2a: case 0x2b: case 0x2c:
            case 0x6e: case 0x6f: case 0x70: case 0x71: case 0x72: case 0x74:
            case 0x75: case 0x76: case 0x77: case 0x78: case 0xfb: case 0xfc:
                return 3;
            case 0x18: return 5;
            case 0xfa: return 4;
            default: return 1;
        }
    }

    // Method indices invoked by a code item (invoke opcodes
    // 0x6e-0x72, 0x74-0x78, 0xfa; the method reference is the unit
    // right after the opcode unit). Width-walked, not naive-scanned.
    private static List<Integer> codeInvokeTargets(byte[] b, int codeOff) {
        List<Integer> out = new ArrayList<Integer>();
        try {
            int insnsSize = u32(b, codeOff + 12);
            int insnsOff = codeOff + 16;
            if (insnsSize <= 0 || insnsSize > 1000000) return out;
            if (insnsOff + insnsSize * 2 > b.length) return out;
            int i = 0;
            while (i < insnsSize) {
                int unit = u16(b, insnsOff + i * 2);
                int op = unit & 0xff;
                int w = insnWidth(op);
                if (w <= 0) w = 1;
                if ((op >= 0x6e && op <= 0x72) || (op >= 0x74 && op <= 0x78)
                        || op == 0xfa) {
                    if (i + 1 < insnsSize) {
                        out.add(Integer.valueOf(u16(b, insnsOff + (i + 1) * 2)));
                    }
                }
                i += w;
            }
        } catch (Throwable ignored) {
        }
        return out;
    }

    // ---- dex tables + class data parsing ----

    private static final class DexTables {
        final String[] strings;
        final String[] types;
        final String[][] protoParams;
        final String[] protoReturn;
        final String[] fieldTypes;
        final String[] methodClasses;
        final int[] methodProtos;
        final String[] methodNames;
        final int classDefsSize;
        final int classDefsOff;

        DexTables(byte[] b) throws Exception {
            if (b.length < 112 || b[0] != 'd' || b[1] != 'e' || b[2] != 'x') {
                throw new Exception("not a dex file");
            }
            int stringIdsSize = u32(b, 56);
            int stringIdsOff = u32(b, 60);
            int typeIdsSize = u32(b, 64);
            int typeIdsOff = u32(b, 68);
            int protoIdsSize = u32(b, 72);
            int protoIdsOff = u32(b, 76);
            int fieldIdsSize = u32(b, 80);
            int fieldIdsOff = u32(b, 84);
            int methodIdsSize = u32(b, 88);
            int methodIdsOff = u32(b, 92);
            classDefsSize = u32(b, 96);
            classDefsOff = u32(b, 100);

            int[] stringOffs = new int[stringIdsSize];
            for (int i = 0; i < stringIdsSize; i++) {
                stringOffs[i] = u32(b, stringIdsOff + i * 4);
            }
            strings = new String[stringIdsSize];
            for (int i = 0; i < stringIdsSize; i++) {
                strings[i] = readMutf8(b, stringOffs[i]);
            }
            types = new String[typeIdsSize];
            for (int i = 0; i < typeIdsSize; i++) {
                int sIdx = u32(b, typeIdsOff + i * 4);
                types[i] = strings[sIdx];
            }
            protoParams = new String[protoIdsSize][];
            protoReturn = new String[protoIdsSize];
            for (int i = 0; i < protoIdsSize; i++) {
                int pOff = protoIdsOff + i * 12;
                int returnIdx = u32(b, pOff + 4);
                int paramsOff = u32(b, pOff + 8);
                protoReturn[i] = types[returnIdx];
                if (paramsOff == 0) {
                    protoParams[i] = new String[0];
                } else {
                    int size = u32(b, paramsOff);
                    String[] ps = new String[size];
                    for (int j = 0; j < size; j++) {
                        ps[j] = types[u16(b, paramsOff + 4 + j * 2)];
                    }
                    protoParams[i] = ps;
                }
            }
            fieldTypes = new String[fieldIdsSize];
            for (int i = 0; i < fieldIdsSize; i++) {
                int o = fieldIdsOff + i * 8;
                fieldTypes[i] = types[u16(b, o + 2)];
            }
            methodClasses = new String[methodIdsSize];
            methodProtos = new int[methodIdsSize];
            methodNames = new String[methodIdsSize];
            for (int i = 0; i < methodIdsSize; i++) {
                int o = methodIdsOff + i * 8;
                methodClasses[i] = types[u16(b, o)];
                methodProtos[i] = u16(b, o + 2);
                methodNames[i] = strings[u32(b, o + 4)];
            }
        }
    }

    private static final class FieldRec {
        int fieldIdx;
        int access;
    }

    private static final class MethodRec {
        int methodIdx;
        int access;
        int codeOff;
    }

    private static final class ClassData {
        final List<FieldRec> fields = new ArrayList<FieldRec>();
        final List<MethodRec> methods = new ArrayList<MethodRec>();
    }

    // Parse a class_data_item. Method/field indices are PER-LIST: the
    // direct-methods list and the virtual-methods list each restart at 0,
    // as do static-fields vs instance-fields (dex format). Accumulating
    // across the lists (v3.28 bug) misattributes most virtual methods.
    private static ClassData parseClassData(byte[] b, int off, DexTables t)
            throws Exception {
        ClassData cd = new ClassData();
        Reader rd = new Reader(b, off);
        int staticFields = rd.uleb128();
        int instanceFields = rd.uleb128();
        int directMethods = rd.uleb128();
        int virtualMethods = rd.uleb128();
        int fIdx = 0;
        for (int f = 0; f < staticFields; f++) {
            fIdx += rd.uleb128();
            int acc = rd.uleb128();
            FieldRec fr = new FieldRec();
            fr.fieldIdx = fIdx;
            fr.access = acc;
            cd.fields.add(fr);
        }
        fIdx = 0;
        for (int f = 0; f < instanceFields; f++) {
            fIdx += rd.uleb128();
            int acc = rd.uleb128();
            FieldRec fr = new FieldRec();
            fr.fieldIdx = fIdx;
            fr.access = acc;
            cd.fields.add(fr);
        }
        int mIdx = 0;
        for (int m = 0; m < directMethods; m++) {
            mIdx += rd.uleb128();
            int acc = rd.uleb128();
            int code = rd.uleb128();
            MethodRec mr = new MethodRec();
            mr.methodIdx = mIdx;
            mr.access = acc;
            mr.codeOff = code;
            cd.methods.add(mr);
        }
        mIdx = 0;
        for (int m = 0; m < virtualMethods; m++) {
            mIdx += rd.uleb128();
            int acc = rd.uleb128();
            int code = rd.uleb128();
            MethodRec mr = new MethodRec();
            mr.methodIdx = mIdx;
            mr.access = acc;
            mr.codeOff = code;
            cd.methods.add(mr);
        }
        return cd;
    }

    // Scan a code item's instructions for const-string (0x1a, 21c) or
    // const-string/jumbo (0x1b, 31c) referencing the marker string index.
    private static boolean codeReferencesString(byte[] b, int codeOff, int stringIdx) {
        try {
            int insnsSize = u32(b, codeOff + 12);
            int insnsOff = codeOff + 16;
            if (insnsSize <= 0 || insnsSize > 1000000) return false;
            if (insnsOff + insnsSize * 2 > b.length) return false;
            for (int i = 0; i < insnsSize; i++) {
                int op = u16(b, insnsOff + i * 2) & 0xff;
                if (op == 0x1a) {
                    if (i + 1 < insnsSize
                            && u16(b, insnsOff + (i + 1) * 2) == stringIdx) {
                        return true;
                    }
                } else if (op == 0x1b) {
                    if (i + 2 < insnsSize) {
                        int idx = u16(b, insnsOff + (i + 1) * 2)
                                | (u16(b, insnsOff + (i + 2) * 2) << 16);
                        if (idx == stringIdx) return true;
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    // True if the code references any const-string starting with prefix.
    private static boolean codeReferencesPrefix(byte[] b, int codeOff,
                                                DexTables t, String prefix) {
        try {
            int insnsSize = u32(b, codeOff + 12);
            int insnsOff = codeOff + 16;
            if (insnsSize <= 0 || insnsSize > 1000000) return false;
            if (insnsOff + insnsSize * 2 > b.length) return false;
            for (int i = 0; i < insnsSize; i++) {
                int op = u16(b, insnsOff + i * 2) & 0xff;
                int idx = -1;
                if (op == 0x1a) {
                    if (i + 1 < insnsSize) idx = u16(b, insnsOff + (i + 1) * 2);
                } else if (op == 0x1b) {
                    if (i + 2 < insnsSize) {
                        idx = u16(b, insnsOff + (i + 1) * 2)
                                | (u16(b, insnsOff + (i + 2) * 2) << 16);
                    }
                }
                if (idx >= 0 && idx < t.strings.length
                        && t.strings[idx] != null
                        && t.strings[idx].startsWith(prefix)) {
                    return true;
                }
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    // Returns the accessor name invoked by this code, or null. Invoke
    // opcodes: 0x6e-0x72 (35c), 0x74-0x78 (3rc), 0xfa (45cc); the method
    // reference is the unit right after the opcode unit.
    private static String codeInvokes(byte[] b, int codeOff,
                                      Set<Integer> targets,
                                      java.util.Map<String, Integer> byName) {
        try {
            int insnsSize = u32(b, codeOff + 12);
            int insnsOff = codeOff + 16;
            if (insnsSize <= 0 || insnsSize > 1000000) return null;
            if (insnsOff + insnsSize * 2 > b.length) return null;
            for (int i = 0; i < insnsSize; i++) {
                int op = u16(b, insnsOff + i * 2) & 0xff;
                if ((op >= 0x6e && op <= 0x72) || (op >= 0x74 && op <= 0x78)
                        || op == 0xfa) {
                    if (i + 1 < insnsSize) {
                        int midx = u16(b, insnsOff + (i + 1) * 2);
                        if (targets.contains(midx)) {
                            for (java.util.Map.Entry<String, Integer> e
                                    : byName.entrySet()) {
                                if (e.getValue() == midx) return e.getKey();
                            }
                            return "?";
                        }
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static void closeQuietly(ZipFile zf) {
        try {
            if (zf != null) zf.close();
        } catch (Throwable ignored) {
        }
    }

    private static byte[] readAll(InputStream in) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        in.close();
        return out.toByteArray();
    }

    private static String descriptorToClass(String desc) {
        if (desc == null) return "?";
        if (desc.startsWith("L") && desc.endsWith(";")) {
            return desc.substring(1, desc.length() - 1).replace('/', '.');
        }
        return desc;
    }

    private static int u16(byte[] b, int off) throws Exception {
        if (off < 0 || off + 1 >= b.length) throw new Exception("u16 OOB @" + off);
        return (b[off] & 0xff) | ((b[off + 1] & 0xff) << 8);
    }

    private static int u32(byte[] b, int off) throws Exception {
        if (off < 0 || off + 3 >= b.length) throw new Exception("u32 OOB @" + off);
        return (b[off] & 0xff) | ((b[off + 1] & 0xff) << 8)
                | ((b[off + 2] & 0xff) << 16) | ((b[off + 3] & 0xff) << 24);
    }

    // MUTF-8 string at a string_data_off (uleb128 utf16 length, then bytes
    // terminated by 0x00).
    private static String readMutf8(byte[] b, int off) throws Exception {
        if (off < 0 || off >= b.length) throw new Exception("string OOB @" + off);
        Reader rd = new Reader(b, off);
        int utf16Len = rd.uleb128();
        int i = rd.pos;
        StringBuilder sb = new StringBuilder(utf16Len);
        while (i < b.length && b[i] != 0) {
            int c = b[i] & 0xff;
            if (c < 0x80) {
                sb.append((char) c);
                i++;
            } else if ((c & 0xe0) == 0xc0) {
                if (i + 1 >= b.length) break;
                sb.append((char) (((c & 0x1f) << 6) | (b[i + 1] & 0x3f)));
                i += 2;
            } else {
                if (i + 2 >= b.length) break;
                sb.append((char) (((c & 0x0f) << 12) | ((b[i + 1] & 0x3f) << 6)
                        | (b[i + 2] & 0x3f)));
                i += 3;
            }
        }
        return sb.toString();
    }

    private static final class Reader {
        private final byte[] b;
        private int pos;

        Reader(byte[] b, int pos) {
            this.b = b;
            this.pos = pos;
        }

        int uleb128() throws Exception {
            int result = 0;
            int shift = 0;
            while (true) {
                if (pos >= b.length) throw new Exception("uleb128 overflow");
                int x = b[pos++] & 0xff;
                result |= (x & 0x7f) << shift;
                if ((x & 0x80) == 0) break;
                shift += 7;
                if (shift > 28) throw new Exception("uleb128 too long");
            }
            return result;
        }
    }
}
