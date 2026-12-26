package io.github.abdurazaaqmohammed.ui.viewer;

import io.github.abdurazaaqmohammed.privilege.api.PrivilegeManager;
import io.github.abdurazaaqmohammed.privilege.api.ShellSession;
import io.github.abdurazaaqmohammed.privilege.internal.AccessManager;
import io.github.abdurazaaqmohammed.privilege.internal.RootManager;
import io.github.abdurazaaqmohammed.util.misc.MpTestLog;
import io.github.abdurazaaqmohammed.util.text.PackageGuards;
import io.github.abdurazaaqmohammed.util.text.ShellQuote;


import android.content.ContentUris;
import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.ProviderInfo;
import android.content.res.Resources;
import android.content.res.XmlResourceParser;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.DocumentsContract;
import android.provider.MediaStore;
import android.provider.OpenableColumns;
import android.util.Log;

import org.xmlpull.v1.XmlPullParser;

import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;


/**
 * Fast replacement for the old LocateActivity path search.
 *
 * <p>Order is cheapest-first and every step is an indexed provider query or a
 * direct file check. The unbounded recursive disk walk that made "Locate" slow
 * is now a last resort: time-boxed, bounded, and cancellable. The single most
 * important speedup is using {@code RELATIVE_PATH + DISPLAY_NAME} from
 * MediaStore (API 29+) to reconstruct the path instead of walking the disk.
 */
public final class SharedPathResolver {

    /**
     * Hard stop for the last-resort disk walk so a huge tree can't hang the UI.
     * This budget is shared by every expensive step (package data dirs + walk)
     * so a no-hit resolution can't stack several full budgets.
     */
    private static final long DISK_WALK_BUDGET_MS = 5000L;

    /** Own budget for the root find over the sharing app's data dirs. */
    private static final long ROOT_FIND_BUDGET_MS = 6000L;
    /**
     * Files at least this big are searched by exact byte size. Apps such as
     * WeChat rename files on disk ("a.apk" -> "a.apk.1"), so a name filter misses
     * them. Size alone does not confirm identity: a size-only hit counts as
     * confirmed only when the file name also matches the shared name under
     * {@link #isConfirmedNameMatch}. Otherwise it stays a potential match.
     */
    static final long SIZE_ONLY_MIN = 64L * 1024L;
    private static final int DISK_WALK_MAX_DIRS = 4000;
    private static final int DISK_WALK_MAX_DEPTH = 6;

    /** Elevated walks shell out per directory, so keep this budget much tighter. */
    private static final int ELEVATED_MAX_DIRS = 600;
    private static final int ELEVATED_MAX_DEPTH = 8;

    private static final String[] LIKELY_DIRS = {
            "Download",
            "Documents",
            "Pictures",
            "DCIM",
            "Movies",
            "Music",
            "Android/media",
            "WhatsApp",
            "Telegram",
    };

    /** Cancellation hook so the activity can stop the walk in onDestroy. */
    public interface Cancel {
        boolean isCancelled();
    }

    public static final class Result {
        public String path;
        /** True when the path exists but only through root/shizuku. */
        public boolean needsElevated;
        /** True when the path is under a protected tree and no backend can read it. */
        public boolean inaccessible;
        /**
         * True when the path is only a same-name guess (name search without a
         * size confirmation). The UI must label these "Potential match" instead
         * of presenting them as the definite file.
         */
        public boolean potential;
        /**
         * True when the content was shared from another Android user/profile
         * (e.g. the work profile). Its file lives in that profile's storage,
         * which this process cannot see, so no lookup is attempted.
         */
        public boolean otherProfile;
        public String displayName;
        public long size = -1;
    }

    /** A name-search hit plus whether the size confirmed it. */
    static final class Hit {
        final String path;
        final boolean sizeMatched;

        Hit(String path, boolean sizeMatched) {
            this.path = path;
            this.sizeMatched = sizeMatched;
        }
    }

    private SharedPathResolver() {
    }

    public static Result resolve(Context ctx, Uri uri, Cancel cancel) {
        return resolve(ctx, uri, null, cancel);
    }

    /**
     * @param sourcePackage package of the app that shared the content, if known
     *                      (lets us search its private data dir first instead of
     *                      guessing by file name across all of storage).
     */
    public static Result resolve(Context ctx, Uri uri, String sourcePackage, Cancel cancel) {
        Result r = new Result();
        if (ctx == null || uri == null) return finish("null-input", r);
        // One shared budget for every expensive step (package data dirs + disk
        // walk). Previously each step got its own full budget, so a miss could
        // burn two to three budgets before returning.
        long deadline = System.currentTimeMillis() + DISK_WALK_BUDGET_MS;
        log("resolve start: " + uri + " sourcePackage=" + sourcePackage);
        MpTestLog.log("share", "resolve start uri=["
                + MpTestLog.escape(String.valueOf(uri))
                + "] sourcePackage=[" + MpTestLog.escape(sourcePackage) + "]");
        try {
            fillMeta(ctx, uri, r);
        } catch (Exception ignored) {
        }
        log("meta: name=" + r.displayName + " size=" + r.size);

        // 0. Cross-profile share (work profile -> personal or back). The system
        // forwards such Uris as content://<userId>@<authority>/..., and the file
        // sits in the other profile's storage (/storage/emulated/<userId>, its
        // /data/user/<userId>), which no step below can reach. Searching anyway
        // only burns the whole budget and, worse, can "find" an unrelated file
        // with the same name in this profile. Stop right away.
        if (isFromOtherUser(uri)) {
            log("step0 uri belongs to another user/profile, skipping lookup");
            r.otherProfile = true;
            return finish("step0-otherProfile", r);
        }

        // 1. file:// — direct, no query at all. The exact path is known.
        try {
            if ("file".equalsIgnoreCase(uri.getScheme())) {
                String p = uri.getPath();
                log("step1 file:// path=" + p);
                MpTestLog.log("share", "step1 file candidate path=["
                        + MpTestLog.escape(p) + "]");
                if (p != null && !p.isEmpty()) {
                    if (accept(ctx, p, r) || (r.inaccessible && r.path != null)) {
                        r.potential = r.size <= 0 || !sizeConsistent(p, r);
                        return finish("step1-file", r);
                    }
                }
            }
        } catch (Exception ignored) {
        }

        // 2. Document Uris — decoded, not searched.
        try {
            if (DocumentsContract.isDocumentUri(ctx, uri)) {
                String p = resolveDocument(ctx, uri, r);
                log("step2 document uri -> " + p);
                MpTestLog.log("share", "step2 document candidate path=["
                        + MpTestLog.escape(p) + "]");
                if (p != null) {
                    if (accept(ctx, p, r) || (r.inaccessible && r.path != null)) {
                        r.potential = r.size <= 0 || !sizeConsistent(p, r);
                        return finish("step2-document", r);
                    }
                }
            }
        } catch (Exception ignored) {
        }

        // 2b. FileProvider Uris. The manifest of the sharing app is the source
        // of truth: it declares which uri path prefix maps to which filesystem
        // root, so arbitrary (also custom) names like /share/... resolve to
        // e.g. /data/data/<pkg>/files instead of falling through to guessing.
        try {
            String p = resolveFileProviderFromManifest(ctx, uri, sourcePackage);
            MpTestLog.log("share", "step2b fileProviderManifest candidate path=["
                    + MpTestLog.escape(p) + "]");
            if (p != null) {
                if (accept(ctx, p, r) || (r.inaccessible && r.path != null)) {
                    r.potential = r.size <= 0 || !sizeConsistent(p, r);
                    return finish("step2b-fileProviderManifest", r);
                }
            }
        } catch (Exception ignored) {
        }

        // 2c. Standard Android FileProvider tag heuristics (e.g.
        // content://<pkg>.fileprovider/files/...) for apps whose provider
        // meta-data cannot be read for some reason.
        try {
            String p = resolveFileProvider(uri, sourcePackage);
            log("step2c heuristic FileProvider -> " + p);
            MpTestLog.log("share", "step2c fileProviderHeuristic candidate path=["
                    + MpTestLog.escape(p) + "]");
            if (p != null && accept(ctx, p, r)) {
                r.potential = r.size <= 0 || !sizeConsistent(p, r);
                return finish("step2c-fileProviderHeuristic", r);
            }
        } catch (Exception ignored) {
        }

        // 3. Deprecated _data column — one indexed query, still instant where present.
        try {
            String p = queryDataColumn(ctx, uri);
            log("step3 _data column -> " + p);
            MpTestLog.log("share", "step3 dataColumn candidate path=["
                    + MpTestLog.escape(p)
                    + "] underStorageRoot=" + (p != null && isUnderStorageRoot(p))
                    + " sizeConsistent=" + (p != null && sizeConsistent(p, r)));
            if (p != null && accept(ctx, p, r)) {
                // The _data value comes from the provider. Trust it as the
                // definite file only inside a storage volume with a matching
                // size. A value that points elsewhere stays a candidate.
                r.potential = !isUnderStorageRoot(p) || r.size <= 0 || !sizeConsistent(p, r);
                return finish("step3-dataColumn", r);
            }
        } catch (Exception ignored) {
        }

        // 4. MediaStore RELATIVE_PATH reconstruction — the fast path that replaces
        // the old disk walk for gallery/downloads shares on Android 10+.
        // This row belongs to the shared content itself, so it is confirmed.
        try {
            String p = resolveViaRelativePath(ctx, uri, r);
            MpTestLog.log("share", "step4 relativePath candidate path=["
                    + MpTestLog.escape(p) + "]");
            if (p != null && accept(ctx, p, r)) {
                r.potential = r.size <= 0 || !sizeConsistent(p, r);
                return finish("step4-relativePath", r);
            }
        } catch (Exception ignored) {
        }

        // 5. Indexed DISPLAY_NAME lookup across the MediaStore collections.
        // Confident only when the size confirms it is the same file; otherwise
        // the newest same-name row is kept as a potential match. This runs
        // BEFORE the expensive searches below: it is one indexed query, and a
        // hit here usually makes them unnecessary.
        Hit potential = null;
        try {
            if (r.displayName != null && !r.displayName.isEmpty()) {
                Hit hit = queryMediaStoreByName(ctx, r.displayName, r.size);
                MpTestLog.log("share", "step5 mediaStoreName name=["
                        + MpTestLog.escape(r.displayName) + "] size=" + r.size
                        + " hitPath=[" + MpTestLog.escape(hit != null ? hit.path : null)
                        + "] sizeMatched=" + (hit != null && hit.sizeMatched));
                if (hit != null && hit.sizeMatched && accept(ctx, hit.path, r)) {
                    r.potential = false;
                    return finish("step5-mediaStoreName", r);
                }
                if (hit != null) potential = hit;
            }
        } catch (Exception ignored) {
        }

        // 6. The sharing app's own data dirs, searched through the same elevated
        // backend the file manager uses to browse /data/data. Scoped to one
        // package, so a name hit here is far more trustworthy than a global
        // same-name match — it replaces the MediaStore guess above. Skipped when
        // the source app is unknown or the time budget is already spent.
        try {
            if (PackageGuards.isPackageNameValid(sourcePackage) && !isCancelled(cancel)) {
                log("step6 searching data dirs of " + sourcePackage);
                Hit hit = searchPackageDataDirs(ctx, sourcePackage, nameForSearch(uri, r),
                        r.size, cancel, deadline);
                log("step6 data dir search -> " + (hit == null ? null : hit.path));
                MpTestLog.log("share", "step6 packageDataDirs sourcePackage=["
                        + MpTestLog.escape(sourcePackage)
                        + "] name=[" + MpTestLog.escape(nameForSearch(uri, r))
                        + "] size=" + r.size
                        + " hitPath=[" + MpTestLog.escape(hit != null ? hit.path : null)
                        + "] sizeMatched=" + (hit != null && hit.sizeMatched));
                if (hit != null) {
                    // Root find may report the raw /data/media/0 path. Prefer
                    // the normal storage path, keep the raw one as fallback.
                    String visible = toVisiblePath(hit.path);
                    if (accept(ctx, visible, r)
                            || (!visible.equals(hit.path) && accept(ctx, hit.path, r))) {
                        r.potential = !hit.sizeMatched;
                        return finish("step6-packageDataDirs", r);
                    }
                }
            }
        } catch (Exception ignored) {
        }
        if (potential != null) {
            // A same-name candidate already exists; burning seconds walking the
            // disk for another guess is what made Locate feel slow. Prefer the
            // indexed candidate and stop.
            MpTestLog.log("share", "step5 potentialFallback candidate path=["
                    + MpTestLog.escape(potential.path) + "]");
            if (accept(ctx, potential.path, r)) {
                r.potential = true;
                return finish("step5-potentialFallback", r);
            }
        }

        // 7. Last resort: bounded walk of the likely dirs only. Same-name hits
        // here are guesses unless the size matches.
        try {
            String name = nameForSearch(uri, r);
            if (name != null && !name.isEmpty() && !isCancelled(cancel)) {
                Hit hit = boundedWalk(ctx, name, r.size, cancel, deadline);
                log("step7 bounded walk -> " + (hit == null ? null : hit.path));
                MpTestLog.log("share", "step7 boundedWalk name=["
                        + MpTestLog.escape(name) + "] size=" + r.size
                        + " hitPath=[" + MpTestLog.escape(hit != null ? hit.path : null)
                        + "] sizeMatched=" + (hit != null && hit.sizeMatched));
                if (hit != null && accept(ctx, hit.path, r)) {
                    r.potential = !hit.sizeMatched;
                    return finish("step7-boundedWalk", r);
                }
            }
        } catch (Exception ignored) {
        }
        log("resolve done: path=" + r.path + " inaccessible=" + r.inaccessible);
        return finish("none", r);
    }

    /** Logs the final locate outcome of one resolve step and returns it. */
    private static Result finish(String step, Result r) {
        MpTestLog.log("share", "locate "
                + (r.path != null && !r.inaccessible ? "success" : "fail")
                + " step=[" + MpTestLog.escape(step)
                + "] match=" + (r.path == null ? "none" : r.potential ? "potential" : "exact")
                + " path=[" + MpTestLog.escape(r.path)
                + "] name=[" + MpTestLog.escape(r.displayName)
                + "] size=" + r.size
                + " needsElevated=" + r.needsElevated
                + " inaccessible=" + r.inaccessible
                + " otherProfile=" + r.otherProfile);
        return r;
    }

    /**
     * True for content Uris whose authority carries a user id other than ours
     * ("10@com.example.provider"). The framework adds that prefix when an
     * intent crosses users/profiles.
     */
    public static boolean isFromOtherUser(Uri uri) {
        if (uri == null || !"content".equalsIgnoreCase(uri.getScheme())) return false;
        String authority = uri.getEncodedAuthority();
        if (authority == null) return false;
        int at = authority.indexOf('@');
        if (at <= 0) return false;
        try {
            int userId = Integer.parseInt(authority.substring(0, at));
            int myUserId = android.os.Process.myUid() / 100000; // PER_USER_RANGE
            return userId >= 0 && userId != myUserId;
        } catch (NumberFormatException e) {
            return false;
        }
    }

    private static String nameForSearch(Uri uri, Result r) {
        if (r.displayName != null && !r.displayName.isEmpty()) return r.displayName;
        try {
            if (uri.getLastPathSegment() != null) {
                return new File(uri.getLastPathSegment()).getName();
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    // ------------------------------------------------------------------ steps

    private static String resolveDocument(Context ctx, Uri uri, Result r) {
        String doc;
        try {
            doc = DocumentsContract.getDocumentId(uri);
        } catch (Exception e) {
            return null;
        }
        if (doc == null) return null;
        String authority = uri.getAuthority();

        if ("com.android.externalstorage.documents".equals(authority)) {
            int colon = doc.indexOf(':');
            String volume = colon < 0 ? "primary" : doc.substring(0, colon);
            String rel = colon < 0 ? "" : doc.substring(colon + 1);
            // The volume name must stay a plain name. A crafted id must not
            // climb out of /storage through ".." or a slash.
            if (volume.contains("/") || volume.contains("..")) return null;
            File base = "primary".equalsIgnoreCase(volume)
                    ? Environment.getExternalStorageDirectory()
                    : new File("/storage/" + volume);
            File f = rel.isEmpty() ? base : new File(base, rel);
            // A relative part with ".." must not escape the volume root.
            if (!isUnderRoot(f.getAbsolutePath(), base.getAbsolutePath())) return null;
            return f.getAbsolutePath();
        }
        if ("com.android.providers.downloads.documents".equals(authority)) {
            if (doc.startsWith("raw:")) {
                // A raw path is provider-supplied text. Accept it only inside
                // a storage volume, never as a pointer to an arbitrary file.
                String raw = doc.substring(4);
                return isUnderStorageRoot(raw) ? raw : null;
            }
            // msf:/msd: ids carry no numeric row — fall through to name lookup.
            try {
                long id = Long.parseLong(doc);
                Uri content = ContentUris.withAppendedId(
                        Uri.parse("content://downloads/public_downloads"), id);
                String p = queryDataColumn(ctx, content);
                if (p != null && isUnderStorageRoot(p)) return p;
            } catch (NumberFormatException ignored) {
            }
            return null;
        }
        if ("com.android.providers.media.documents".equals(authority)) {
            int colon = doc.indexOf(':');
            if (colon > 0) {
                String type = doc.substring(0, colon);
                String id = doc.substring(colon + 1);
                Uri collection = mediaCollectionFor(type);
                if (collection != null) {
                    try {
                        Uri content = ContentUris.withAppendedId(collection, Long.parseLong(id));
                        String p = queryDataColumn(ctx, content);
                        if (p != null && isUnderStorageRoot(p)) return p;
                        // _data is null on Android 10+; reuse the relative-path step.
                        return resolveViaRelativePath(ctx, content, r);
                    } catch (NumberFormatException ignored) {
                    }
                }
            }
        }
        return null;
    }

    private static Uri mediaCollectionFor(String type) {
        if ("image".equals(type)) return MediaStore.Images.Media.EXTERNAL_CONTENT_URI;
        if ("video".equals(type)) return MediaStore.Video.Media.EXTERNAL_CONTENT_URI;
        if ("audio".equals(type)) return MediaStore.Audio.Media.EXTERNAL_CONTENT_URI;
        if (Build.VERSION.SDK_INT >= 29
                && ("document".equals(type) || "download".equals(type) || "file".equals(type))) {
            return MediaStore.Downloads.EXTERNAL_CONTENT_URI;
        }
        if (Build.VERSION.SDK_INT >= 29) return MediaStore.Files.getContentUri("external");
        return null;
    }

    private static String resolveFileProvider(Uri uri, String sourcePackage) {
        if (uri == null) return null;
        String auth = uri.getAuthority();
        if (auth == null || !auth.contains("provider")) return null;
        String pkg = sourcePackage;
        if (pkg == null || pkg.isEmpty()) {
            pkg = packageFromAuthority(auth);
        }
        if (pkg == null || pkg.isEmpty()) return null;

        String path = uri.getPath();
        if (path == null || path.isEmpty()) return null;
        if (path.startsWith("/")) path = path.substring(1);

        int slash = path.indexOf('/');
        if (slash < 0) return null;
        String rootTag = path.substring(0, slash);
        String relPath = path.substring(slash + 1);

        // Standard Android FileProvider tag mappings:
        // <files-path> -> /data/data/<pkg>/files or /data/user/0/<pkg>/files
        // <cache-path> -> /data/data/<pkg>/cache
        // <external-files-path> -> /storage/emulated/0/Android/data/<pkg>/files
        // <external-cache-path> -> /storage/emulated/0/Android/data/<pkg>/cache
        // <external-path> -> /storage/emulated/0
        // <root-path> -> /
        File baseDir = null;
        if ("files".equals(rootTag) || "files_path".equals(rootTag) || "my_files".equals(rootTag)) {
            baseDir = new File("/data/user/0/" + pkg + "/files");
        } else if ("cache".equals(rootTag) || "cache_path".equals(rootTag) || "my_cache".equals(rootTag)) {
            baseDir = new File("/data/user/0/" + pkg + "/cache");
        } else if ("external_files".equals(rootTag) || "external-files-path".equals(rootTag) || "external_files_path".equals(rootTag)) {
            baseDir = new File(Environment.getExternalStorageDirectory(), "Android/data/" + pkg + "/files");
        } else if ("external_cache".equals(rootTag) || "external-cache-path".equals(rootTag) || "external_cache_path".equals(rootTag)) {
            baseDir = new File(Environment.getExternalStorageDirectory(), "Android/data/" + pkg + "/cache");
        } else if ("external".equals(rootTag) || "external-path".equals(rootTag) || "external_path".equals(rootTag)) {
            baseDir = Environment.getExternalStorageDirectory();
        } else if ("root".equals(rootTag) || "root-path".equals(rootTag) || "root_path".equals(rootTag)) {
            baseDir = new File("/");
        }

        if (baseDir != null) {
            File target = new File(baseDir, relPath);
            // A ".." segment in the uri must not escape the declared root.
            if (!isUnderRoot(target.getAbsolutePath(), baseDir.getAbsolutePath())) return null;
            return target.getAbsolutePath();
        }
        return null;
    }

    /**
     * Resolves a {@code content://<authority>/<name>/<rel>} FileProvider uri by
     * reading the sharing app's own {@code FILE_PROVIDER_PATHS} meta-data, the
     * same xml the provider itself uses. This is what makes app-private
     * locations ({@code /data/data/<pkg>/files/...}, custom cache roots, …)
     * resolvable without guessing: every declared
     * {@code <files-path name="share" path="out" />} style entry maps a uri
     * prefix to a concrete filesystem root.
     *
     * @return absolute path candidate, or null when the authority is not a
     *         FileProvider-style provider we can inspect
     */
    private static String resolveFileProviderFromManifest(Context ctx, Uri uri, String sourcePackage) {
        if (uri == null || !"content".equalsIgnoreCase(uri.getScheme())) return null;
        String auth = uri.getAuthority();
        if (auth == null || auth.isEmpty()) return null;
        String pkg = sourcePackage;
        ProviderInfo provider = null;
        try {
            PackageManager pm = ctx.getPackageManager();
            if (pkg != null && !pkg.isEmpty()) {
                provider = findProviderForAuthority(pm, pkg, auth);
            }
            if (provider == null) {
                // Unknown source: scan installed providers for the authority.
                for (ProviderInfo pi : pm.queryContentProviders(null, 0,
                        PackageManager.GET_META_DATA)) {
                    if (pi != null && auth.equals(pi.authority)) {
                        provider = pi;
                        break;
                    }
                }
            }
        } catch (Exception e) {
            log("manifest provider lookup failed: " + e);
            MpTestLog.log("share", "manifest provider lookup fail authority=["
                    + MpTestLog.escape(auth)
                    + "] error=[" + MpTestLog.escape(MpTestLog.stack(e)) + "]");
            return null;
        }
        if (provider == null || provider.metaData == null) return null;

        int xmlId = 0;
        for (String key : FILE_PROVIDER_META_KEYS) {
            try {
                xmlId = provider.metaData.getInt(key, 0);
            } catch (Exception ignored) {
            }
            if (xmlId != 0) break;
        }
        if (xmlId == 0) return null;

        String path = uri.getPath();
        if (path == null || path.isEmpty()) return null;
        if (path.startsWith("/")) path = path.substring(1);
        int slash = path.indexOf('/');
        if (slash <= 0) return null;
        String prefix = path.substring(0, slash);
        String rest = path.substring(slash + 1);

        try {
            Resources res = ctx.getPackageManager()
                    .getResourcesForApplication(provider.packageName);
            List<PathEntry> entries = parseProviderPaths(res.getXml(xmlId));
            for (PathEntry entry : entries) {
                if (!prefix.equals(entry.name) && !prefix.equals(entry.tag)) continue;
                String base = baseForTag(ctx, provider.packageName, entry);
                if (base == null) continue;
                StringBuilder rel = new StringBuilder();
                if (entry.path != null && !entry.path.isEmpty() && !".".equals(entry.path)) {
                    rel.append(entry.path);
                    if (rel.charAt(rel.length() - 1) != '/') rel.append('/');
                }
                if (rest != null && !rest.isEmpty()) rel.append(rest);
                String candidate = new File(base, rel.toString()).getAbsolutePath();
                // A ".." segment in the uri must not escape the declared root.
                if (!isUnderRoot(candidate, base)) continue;
                log("manifest provider hit: " + candidate);
                MpTestLog.log("share", "manifest provider hit prefix=["
                        + MpTestLog.escape(prefix)
                        + "] candidate=[" + MpTestLog.escape(candidate) + "]");
                return candidate;
            }
            log("manifest provider parsed, but no entry matches uri prefix '" + prefix + "'");
            MpTestLog.log("share", "manifest provider no entry prefix=["
                    + MpTestLog.escape(prefix)
                    + "] authority=[" + MpTestLog.escape(auth) + "]");
        } catch (Exception e) {
            log("manifest provider parse failed: " + e);
            MpTestLog.log("share", "manifest provider parse fail authority=["
                    + MpTestLog.escape(auth)
                    + "] error=[" + MpTestLog.escape(MpTestLog.stack(e)) + "]");
        }
        return null;
    }

    /** Keys apps use to declare their provider paths xml. */
    private static final String[] FILE_PROVIDER_META_KEYS = {
            "android.support.FILE_PROVIDER_PATHS",
            "androidx.core.content.FileProvider.FILE_PROVIDER_PATHS",
    };

    private static ProviderInfo findProviderForAuthority(
            PackageManager pm, String pkg, String authority) {
        try {
            PackageInfo pi = pm.getPackageInfo(pkg,
                    PackageManager.GET_PROVIDERS
                            | PackageManager.GET_META_DATA);
            if (pi != null && pi.providers != null) {
                for (ProviderInfo p : pi.providers) {
                    if (p != null && authority.equals(p.authority)) return p;
                }
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    /** One parsed {@code <tag name=... root=... path=.../>} xml entry. */
    private static final class PathEntry {
        String tag;
        String name;
        String root;
        String path;
    }

    private static List<PathEntry> parseProviderPaths(XmlResourceParser parser)
            throws Exception {
        List<PathEntry> entries = new ArrayList<>();
        try {
            int event = parser.getEventType();
            while (event != XmlPullParser.END_DOCUMENT) {
                if (event == XmlPullParser.START_TAG) {
                    PathEntry entry = new PathEntry();
                    entry.tag = parser.getName();
                    for (int i = 0; i < parser.getAttributeCount(); i++) {
                        String attr = parser.getAttributeName(i);
                        String value = parser.getAttributeValue(i);
                        if ("name".equals(attr)) entry.name = value;
                        else if ("root".equals(attr)) entry.root = value;
                        else if ("path".equals(attr)) entry.path = value;
                    }
                    if (entry.name == null || entry.name.isEmpty()) entry.name = entry.tag;
                    entries.add(entry);
                }
                event = parser.next();
            }
        } finally {
            try {
                parser.close();
            } catch (Exception ignored) {
            }
        }
        return entries;
    }

    /** Filesystem root for a provider xml tag, mirroring androidx FileProvider. */
    private static String baseForTag(Context ctx, String pkg, PathEntry entry) {
        String root = entry.root == null ? "" : entry.root;
        File base;
        switch (entry.tag) {
            case "root-path":
                base = new File(root.isEmpty() ? "/" : root);
                break;
            case "files-path": {
                String dataDir = dataDirOf(ctx, pkg);
                if (dataDir == null) return null;
                base = new File(dataDir, "files");
                break;
            }
            case "cache-path": {
                String dataDir = dataDirOf(ctx, pkg);
                if (dataDir == null) return null;
                base = new File(dataDir, "cache");
                break;
            }
            case "external-path":
                base = Environment.getExternalStorageDirectory();
                break;
            case "external-files-path":
                base = new File(Environment.getExternalStorageDirectory(),
                        "Android/data/" + pkg + "/files");
                break;
            case "external-cache-path":
                base = new File(Environment.getExternalStorageDirectory(),
                        "Android/data/" + pkg + "/cache");
                break;
            case "external-media-path":
                base = new File(Environment.getExternalStorageDirectory(),
                        "Android/data/" + pkg + "/media");
                break;
            default:
                // Custom tags only make sense when they carry a root attribute.
                if (!root.startsWith("/")) return null;
                base = new File(root);
                break;
        }
        if (base == null) return null;
        return root.isEmpty() || "root-path".equals(entry.tag)
                ? base.getAbsolutePath()
                : new File(base, root).getAbsolutePath();
    }

    private static String dataDirOf(Context ctx, String pkg) {
        try {
            ApplicationInfo info = ctx.getPackageManager()
                    .getApplicationInfo(pkg, 0);
            if (info != null && info.dataDir != null && !info.dataDir.isEmpty()) return info.dataDir;
        } catch (Exception ignored) {
        }
        return "/data/user/0/" + pkg;
    }

    private static void log(String message) {
        Log.d("SharedPathResolver", message);
    }

    private static String packageFromAuthority(String authority) {
        if (authority == null || authority.isEmpty()) return null;
        if (authority.startsWith("com.android.") || authority.startsWith("android.")) return null;
        String candidate = authority;
        while (candidate != null && !candidate.isEmpty()) {
            if (PackageGuards.isPackageNameValid(candidate)) return candidate;
            int dot = candidate.lastIndexOf('.');
            if (dot <= 0) break;
            candidate = candidate.substring(0, dot);
        }
        return null;
    }

    private static String queryDataColumn(Context ctx, Uri uri) {
        String[] projection = {MediaStore.MediaColumns.DATA};
        try (Cursor c = ctx.getContentResolver().query(uri, projection, null, null, null)) {
            if (c != null && c.moveToFirst()) {
                int idx = c.getColumnIndex(MediaStore.MediaColumns.DATA);
                if (idx >= 0) {
                    String p = c.getString(idx);
                    if (p != null && !p.isEmpty()) return p;
                }
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    /**
     * Rebuilds {@code /storage/emulated/0/<RELATIVE_PATH>/<DISPLAY_NAME>} from a
     * single MediaStore query. One indexed lookup instead of a filesystem walk.
     */
    private static String resolveViaRelativePath(Context ctx, Uri uri, Result r) {
        if (Build.VERSION.SDK_INT < 29) return null;
        String[] projection = {
                MediaStore.MediaColumns.DATA,
                MediaStore.MediaColumns.DISPLAY_NAME,
                MediaStore.MediaColumns.RELATIVE_PATH,
        };
        try (Cursor c = ctx.getContentResolver().query(uri, projection, null, null, null)) {
            if (c == null || !c.moveToFirst()) return null;
            int dataIdx = c.getColumnIndex(MediaStore.MediaColumns.DATA);
            if (dataIdx >= 0) {
                String p = c.getString(dataIdx);
                if (p != null && !p.isEmpty() && isUnderStorageRoot(p)) return p;
            }
            int nameIdx = c.getColumnIndex(MediaStore.MediaColumns.DISPLAY_NAME);
            int relIdx = c.getColumnIndex(MediaStore.MediaColumns.RELATIVE_PATH);
            String name = nameIdx >= 0 ? c.getString(nameIdx) : r.displayName;
            String rel = relIdx >= 0 ? c.getString(relIdx) : null;
            if (name == null || name.isEmpty()) return null;
            File ext = Environment.getExternalStorageDirectory();
            if (ext == null) return null;
            File candidate = (rel == null || rel.isEmpty())
                    ? new File(ext, name) : new File(new File(ext, rel), name);
            // RELATIVE_PATH or DISPLAY_NAME with ".." must not escape storage.
            if (!isUnderRoot(candidate.getAbsolutePath(), ext.getAbsolutePath())) return null;
            return candidate.getAbsolutePath();
        } catch (Exception ignored) {
            return null;
        }
    }

    /**
     * Searches the sharing app's private data dirs through the elevated backend
     * — the same {@code listWithStat} call the file manager uses to browse
     * {@code /data/data}. Plain {@code File.listFiles()} always returns null
     * there for the app uid, which is why the old resolver never found these.
     */
    private static Hit searchPackageDataDirs(Context ctx, String pkg, String name,
                                             long size, Cancel cancel, long deadline) {
        if (name == null || name.isEmpty()) return null;
        boolean elevated;
        try {
            elevated = PrivilegeManager.Files.fileOpsOn(ctx);
        } catch (Exception e) {
            elevated = false;
        }
        MpTestLog.log("share", "packageDataDirs start pkg=["
                + MpTestLog.escape(pkg)
                + "] name=[" + MpTestLog.escape(name)
                + "] size=" + size + " elevated=" + elevated);
        List<String> bases = new ArrayList<>(4);
        bases.add("/data/user/0/" + pkg);
        bases.add("/data/user_de/0/" + pkg);
        try {
            File ext = Environment.getExternalStorageDirectory();
            if (ext != null) bases.add(new File(ext, "Android/data/" + pkg).getAbsolutePath());
        } catch (Exception ignored) {
        }
        // /data/data/<pkg> is the same directory as /data/user/0/<pkg> on
        // modern Android; walking both doubled the elevated work for nothing.
        bases.add("/data/data/" + pkg);
        int[] visited = {0};
        // One root find round-trip beats a per-directory shell walk by orders
        // of magnitude on large data trees, so try it first when root is the
        // active backend. Shizuku has no equivalent single-shot command here.
        if (elevated && AccessManager.active(ctx) == AccessManager.Backend.ROOT) {
            // Large apps (WeChat, QQ, ...) keep huge data trees. Root find
            // gets its own budget, separate from the shared walk budget. The raw /data/media/0 path is added because
            // the app mount namespace can hide other apps' Android/data.
            List<String> rootBases = new ArrayList<>(bases.size() + 1);
            rootBases.add("/data/media/0/Android/data/" + pkg);
            rootBases.addAll(bases);
            if (MpTestLog.ENABLED) {
                StringBuilder sb = new StringBuilder();
                for (String base : rootBases) sb.append('[').append(MpTestLog.escape(base)).append(']');
                MpTestLog.log("share", "packageDataDirs rootFind bases=" + sb);
            }
            Hit fast = findWithRoot(ctx, rootBases, name, size,
                    System.currentTimeMillis() + ROOT_FIND_BUDGET_MS);
            MpTestLog.log("share", "packageDataDirs rootFind hitPath=["
                    + MpTestLog.escape(fast != null ? fast.path : null)
                    + "] sizeMatched=" + (fast != null && fast.sizeMatched));
            if (fast != null) return fast;
        }
        boolean userZeroReachable = false;
        for (String base : bases) {
            if (isCancelled(cancel) || System.currentTimeMillis() > deadline) return null;
            boolean reachable;
            try {
                reachable = new File(base).isDirectory() || PrivilegeManager.Files.exists(ctx, base);
            } catch (Exception e) {
                reachable = false;
            }
            if (MpTestLog.ENABLED) {
                MpTestLog.log("share", "packageDataDirs base=["
                        + MpTestLog.escape(base)
                        + "] reachable=" + reachable + " elevated=" + elevated);
            }
            if (!reachable) continue;
            // Without an elevated backend only the external dir is listable.
            if (!elevated && base.startsWith("/data/")) continue;
            if (base.startsWith("/data/user/0/")) userZeroReachable = true;
            else if (base.equals("/data/data/" + pkg) && userZeroReachable) continue;
            Hit hit = searchElevatedTree(ctx, base, name, size, cancel, deadline, visited);
            if (MpTestLog.ENABLED) {
                MpTestLog.log("share", "packageDataDirs tree base=["
                        + MpTestLog.escape(base)
                        + "] hitPath=[" + MpTestLog.escape(hit != null ? hit.path : null)
                        + "] sizeMatched=" + (hit != null && hit.sizeMatched)
                        + " visited=" + visited[0]);
            }
            if (hit != null) return hit;
        }
        MpTestLog.log("share", "packageDataDirs fail pkg=["
                + MpTestLog.escape(pkg)
                + "] name=[" + MpTestLog.escape(name) + "] size=" + size);
        return null;
    }

    /**
     * Single-shot {@code find} through the root shell over the given base
     * dirs. Returns a hit as soon as a size-matched path shows up; without a
     * usable size the first same-name path wins. Null when the shell finds
     * nothing or fails, which sends the caller to the ordinary walk.
     */
    private static Hit findWithRoot(Context ctx, List<String> bases, String name, long size,
                                    long deadline) {
        // Phase 1: shallow find. Download folders of most apps are a few
        // levels deep, so this usually hits in well under a second.
        Hit hit = runRootFind(ctx, bases, name, size, 5, deadline);
        MpTestLog.log("share", "rootFind shallow hitPath=["
                + MpTestLog.escape(hit != null ? hit.path : null)
                + "] sizeMatched=" + (hit != null && hit.sizeMatched));
        if (hit != null && hit.sizeMatched) return hit;
        // Phase 2: full depth. A shallow size-only candidate does not stop
        // the search for a name-confirmed hit deeper in the tree.
        Hit deep = runRootFind(ctx, bases, name, size, -1, deadline);
        MpTestLog.log("share", "rootFind deep hitPath=["
                + MpTestLog.escape(deep != null ? deep.path : null)
                + "] sizeMatched=" + (deep != null && deep.sizeMatched));
        if (deep != null && (deep.sizeMatched || hit == null)) return deep;
        return hit;
    }

    private static Hit runRootFind(Context ctx, List<String> bases, String name, long size,
                                   int maxDepth, long deadline) {
        long remainingMs = deadline - System.currentTimeMillis();
        if (remainingMs <= 0) {
            MpTestLog.log("share", "rootFind fail budgetSpent name=["
                    + MpTestLog.escape(name) + "] size=" + size
                    + " maxDepth=" + maxDepth);
            return null;
        }
        int timeoutSec = (int) Math.max(1, (remainingMs + 999) / 1000);
        StringBuilder cmd = new StringBuilder("find");
        for (String base : bases) cmd.append(' ').append(shellQuote(base));
        if (maxDepth > 0) cmd.append(" -maxdepth ").append(maxDepth);
        boolean sizeOnly = size >= SIZE_ONLY_MIN;
        cmd.append(" -type f");
        if (sizeOnly) {
            // Exact byte size only: finds the file also when the app renamed it.
            cmd.append(" -size ").append(size).append('c');
        } else {
            // Small or unknown size: name match, plus the renamed form "name.N".
            cmd.append(" \\( -name ").append(shellQuote(name))
                    .append(" -o -name ").append(shellQuote(name + ".*")).append(" \\)");
            // A size filter makes every printed line a confirmed hit, so a
            // truncated (timed out) output is still usable.
            if (size > 0) cmd.append(" -size ").append(size).append('c');
        }
        cmd.append(" -exec stat -c %s::%n {} + 2>/dev/null | head -n 20");
        if (MpTestLog.ENABLED) {
            MpTestLog.log("share", "rootFind run name=["
                    + MpTestLog.escape(name) + "] size=" + size
                    + " sizeOnly=" + sizeOnly + " maxDepth=" + maxDepth
                    + " timeoutSec=" + timeoutSec
                    + " cmd=[" + MpTestLog.escape(cmd.toString()) + "]");
        }
        try {
            ShellSession.ShellResult r = RootManager.getInstance(ctx)
                    .executeGlobalNs(cmd.toString(), timeoutSec);
            Hit hit = sizeOnly ? hitFromSizeOnlyOutput(r.output(), size, name)
                    : hitFromStatOutput(r.output(), size, name);
            if (MpTestLog.ENABLED) {
                MpTestLog.log("share", "rootFind output name=["
                        + MpTestLog.escape(name) + "] size=" + size
                        + " sizeOnly=" + sizeOnly
                        + " match=" + (hit == null ? "none"
                                : hit.sizeMatched ? "exact" : "potential")
                        + " hitPath=[" + MpTestLog.escape(hit != null ? hit.path : null)
                        + "] outputLines=" + (r.output() == null || r.output().isEmpty()
                                ? 0 : r.output().split("\n", -1).length));
            }
            if (hit == null) return null;
            return hit;
        } catch (Exception e) {
            MpTestLog.log("share", "rootFind exception name=["
                    + MpTestLog.escape(name) + "] size=" + size
                    + " error=[" + MpTestLog.escape(MpTestLog.stack(e)) + "]");
            return null;
        }
    }

    /** Maps the raw /data/media/0 path back to the normal /storage/emulated/0 path. */
    static String toVisiblePath(String path) {
        if (path != null && path.startsWith("/data/media/0/")) {
            return "/storage/emulated/0/" + path.substring("/data/media/0/".length());
        }
        return path;
    }

    /**
     * Parses {@code stat -c %s::%n} lines into the best hit. Confirmed only
     * when the size matches AND the name passes {@link #isConfirmedNameMatch}
     * (the find pattern also returns "name.*" variants like "a.apk.bak");
     * anything else is kept as a potential candidate. Unknown size never
     * confirms.
     */
    static Hit hitFromStatOutput(String output, long size, String name) {
        if (output == null) return null;
        Hit nameMatch = null;
        for (String line : output.split("\n")) {
            int sep = line.indexOf("::");
            if (sep <= 0) continue;
            String path = line.substring(sep + 2).trim();
            if (path.isEmpty()) continue;
            long len;
            try {
                len = Long.parseLong(line.substring(0, sep).trim());
            } catch (NumberFormatException e) {
                continue;
            }
            String fileName = path.substring(path.lastIndexOf('/') + 1);
            if (size > 0 && len == size && isConfirmedNameMatch(fileName, name)) {
                return new Hit(path, true);
            }
            if (nameMatch == null) nameMatch = new Hit(path, false);
        }
        return nameMatch;
    }

    /**
     * Parses size-only find output. Every line has the exact size. A line whose
     * file name matches the shared name under {@link #isConfirmedNameMatch}
     * is a confirmed hit. A size match
     * with an unrelated name is only a potential match: another file in the
     * same data dir can share the exact byte size.
     */
    static Hit hitFromSizeOnlyOutput(String output, long size, String name) {
        if (output == null) return null;
        Hit first = null;
        for (String line : output.split("\n")) {
            int sep = line.indexOf("::");
            if (sep <= 0) continue;
            String path = line.substring(sep + 2).trim();
            if (path.isEmpty()) continue;
            long len;
            try {
                len = Long.parseLong(line.substring(0, sep).trim());
            } catch (NumberFormatException e) {
                continue;
            }
            if (len != size) continue;
            String fileName = path.substring(path.lastIndexOf('/') + 1);
            if (isConfirmedNameMatch(fileName, name)) {
                return new Hit(path, true);
            }
            if (first == null) first = new Hit(path, false);
        }
        return first;
    }

    /**
     * Whether an on-disk file name can confirm identity against the shared
     * name (combined with an exact size match by callers). Exact name, or the
     * shared name followed by a rename suffix apps actually add: ".1"
     * (WeChat "a.apk.1"), "(1)" / " (1)", a separator plus digits
     * ("a.apk_1", "a.apk-1"), or a copy marker ("a.apk (copy)",
     * "a.apk（副本）"). A separator followed by arbitrary text is NOT
     * enough: "a.apk-old" and "a.apk_backup" are neighbouring versions
     * that happen to share a prefix (and often the exact same size), and
     * a bare prefix ("a.apk.bak", "a.apk2") never confirms either.
     */
    static boolean isConfirmedNameMatch(String fileName, String sharedName) {
        if (fileName == null || sharedName == null || sharedName.isEmpty()) return false;
        if (fileName.equals(sharedName)) return true;
        if (!fileName.startsWith(sharedName)) return false;
        String rest = fileName.substring(sharedName.length());
        if (rest.matches("\\.\\d+")) return true;               // a.apk.1
        if (rest.matches(" ?\\(\\d+\\)")) return true;         // a.apk(1), a.apk (1)
        if (rest.matches("[ _-]\\d+")) return true;            // a.apk_1, a.apk-1, a.apk 1
        // Copy markers, matching the app's own "(copy)" / "（副本）" naming.
        if (rest.matches("(?i) ?\\((copy|副本)( \\d+)?\\)")) return true;
        if (rest.matches(" ?（副本 ?\\d*）")) return true;
        return rest.matches("(?i)[ _-]+(copy|副本)([ _-]?\\d+)?"); // a.apk - copy
    }

    private static String shellQuote(String s) {
        return ShellQuote.quoteForSh(s);
    }

    /**
     * Iterative bounded DFS using the elevated listing backend (root/shizuku),
     * falling back to plain listing for world-readable trees. Mirrors how the
     * file manager lists protected dirs instead of relying on the app uid.
     */
    private static Hit searchElevatedTree(Context ctx, String base, String name, long size,
                                          Cancel cancel, long deadline, int[] visited) {
        Deque<String> paths = new ArrayDeque<>();
        Deque<Integer> depths = new ArrayDeque<>();
        paths.push(base);
        depths.push(0);
        Hit nameMatch = null;
        Hit sizeOnlyMatch = null;
        while (!paths.isEmpty()) {
            if (isCancelled(cancel) || System.currentTimeMillis() > deadline) {
                MpTestLog.log("share", "elevatedTree stop cancelledOrDeadline base=["
                        + MpTestLog.escape(base)
                        + "] name=[" + MpTestLog.escape(name)
                        + "] visited=" + visited[0]);
                return nameMatch != null ? nameMatch : sizeOnlyMatch;
            }
            if (visited[0]++ > ELEVATED_MAX_DIRS) {
                MpTestLog.log("share", "elevatedTree stop maxDirs base=["
                        + MpTestLog.escape(base)
                        + "] name=[" + MpTestLog.escape(name)
                        + "] visited=" + visited[0]);
                return nameMatch != null ? nameMatch : sizeOnlyMatch;
            }
            String dir = paths.pop();
            int depth = depths.pop();
            if (depth > ELEVATED_MAX_DEPTH) continue;
            if (isOwnStagingDir(ctx, dir)) continue;
            File[] entries = listDirAny(ctx, dir);
            if (entries == null) continue;
            for (File child : entries) {
                if (isCancelled(cancel) || System.currentTimeMillis() > deadline) {
                    return nameMatch != null ? nameMatch : sizeOnlyMatch;
                }
                String childName;
                boolean isDir;
                long len;
                try {
                    childName = child.getName();
                    isDir = child.isDirectory();
                    len = child.length();
                } catch (Exception ignored) {
                    continue;
                }
                if (isDir) {
                    if (depth < ELEVATED_MAX_DEPTH) {
                        paths.push(dir + "/" + childName);
                        depths.push(depth + 1);
                    }
                } else if (isConfirmedNameMatch(childName, name)) {
                    if (size > 0 && len == size) {
                        if (MpTestLog.ENABLED) {
                            MpTestLog.log("share", "elevatedTree exact sharedName=["
                                    + MpTestLog.escape(name)
                                    + "] fileName=[" + MpTestLog.escape(childName)
                                    + "] size=" + size + " len=" + len
                                    + " path=[" + MpTestLog.escape(dir + "/" + childName) + "]");
                        }
                        return new Hit(dir + "/" + childName, true);
                    }
                    if (nameMatch == null) {
                        nameMatch = new Hit(dir + "/" + childName, false);
                        if (MpTestLog.ENABLED) {
                            MpTestLog.log("share", "elevatedTree potential nameMatch sharedName=["
                                    + MpTestLog.escape(name)
                                    + "] fileName=[" + MpTestLog.escape(childName)
                                    + "] size=" + size + " len=" + len
                                    + " path=[" + MpTestLog.escape(nameMatch.path) + "]");
                        }
                    }
                } else if (size >= SIZE_ONLY_MIN && len == size) {
                    // Exact size with an unrelated name is only a candidate.
                    // Keep searching for a name-confirmed hit first.
                    if (sizeOnlyMatch == null) {
                        sizeOnlyMatch = new Hit(dir + "/" + childName, false);
                        if (MpTestLog.ENABLED) {
                            MpTestLog.log("share", "elevatedTree potential sizeOnly sharedName=["
                                    + MpTestLog.escape(name)
                                    + "] fileName=[" + MpTestLog.escape(childName)
                                    + "] size=" + size + " len=" + len
                                    + " path=[" + MpTestLog.escape(sizeOnlyMatch.path) + "]");
                        }
                    }
                }
            }
        }
        return nameMatch != null ? nameMatch : sizeOnlyMatch;
    }

    /** Plain listing first (free); elevated shell listing for protected trees. */
    private static File[] listDirAny(Context ctx, String dir) {
        try {
            File[] plain = new File(dir).listFiles();
            if (plain != null && plain.length > 0) return plain;
            File[] elevated = PrivilegeManager.Files.listWithStat(ctx, dir);
            if (elevated != null && elevated.length > 0) return elevated;
            return plain != null ? plain : elevated;
        } catch (Exception e) {
            try {
                return PrivilegeManager.Files.listWithStat(ctx, dir);
            } catch (Exception ignored) {
                return null;
            }
        }
    }

    private static Hit queryMediaStoreByName(Context ctx, String name, long size) {
        List<Uri> collections = new ArrayList<>(5);
        collections.add(MediaStore.Images.Media.EXTERNAL_CONTENT_URI);
        collections.add(MediaStore.Video.Media.EXTERNAL_CONTENT_URI);
        collections.add(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI);
        if (Build.VERSION.SDK_INT >= 29) {
            collections.add(MediaStore.Downloads.EXTERNAL_CONTENT_URI);
            collections.add(MediaStore.Files.getContentUri("external"));
        }
        String selection = MediaStore.MediaColumns.DISPLAY_NAME + "=?";
        String[] args = {name};
        String[] projection = {
                MediaStore.MediaColumns.DATA,
                MediaStore.MediaColumns.SIZE,
                MediaStore.MediaColumns.DATE_MODIFIED,
        };
        Hit best = null;
        for (Uri collection : collections) {
            // Newest row first: when size cannot confirm anything, the most
            // recently modified same-name file is the likeliest match (the
            // first-found rule used to hand back any ancient copy).
            try (Cursor c = ctx.getContentResolver().query(
                    collection, projection, selection, args,
                    MediaStore.MediaColumns.DATE_MODIFIED + " DESC")) {
                if (c == null || c.getColumnIndex(MediaStore.MediaColumns.DATA) < 0) continue;
                int dataIdx = c.getColumnIndex(MediaStore.MediaColumns.DATA);
                int sizeIdx = c.getColumnIndex(MediaStore.MediaColumns.SIZE);
                while (c.moveToNext()) {
                    String p = c.getString(dataIdx);
                    if (p == null || p.isEmpty()) continue;
                    if (MpTestLog.ENABLED) {
                        MpTestLog.log("share", "mediaStoreName row name=["
                                + MpTestLog.escape(name) + "] size=" + size
                                + " rowSize=" + (sizeIdx >= 0 ? c.getLong(sizeIdx) : -1)
                                + " collection=[" + MpTestLog.escape(String.valueOf(collection))
                                + "] path=[" + MpTestLog.escape(p) + "]");
                    }
                    if (size > 0 && sizeIdx >= 0 && c.getLong(sizeIdx) == size) {
                        if (new File(p).exists()) return new Hit(p, true);
                        // Size confirms the row but the file is gone; keep it
                        // as a better-than-nothing candidate for this collection.
                        if (best == null) best = new Hit(p, false);
                    } else if (best == null) {
                        best = new Hit(p, false);
                    }
                }
            } catch (Exception ignored) {
            }
        }
        MpTestLog.log("share", "mediaStoreName result name=["
                + MpTestLog.escape(name) + "] size=" + size
                + " match=" + (best == null ? "none"
                        : best.sizeMatched ? "exact" : "potential")
                + " path=[" + MpTestLog.escape(best != null ? best.path : null) + "]");
        return best;
    }

    private static Hit boundedWalk(Context ctx, String name, long size, Cancel cancel, long deadline) {
        int[] visited = {0};
        Hit nameMatch = null;
        for (String root : candidateRoots(ctx)) {
            if (isCancelled(cancel) || System.currentTimeMillis() > deadline) return nameMatch;
            File rootFile = new File(root);
            if (!rootFile.isDirectory()) continue;
            Hit hit = searchDir(ctx, rootFile, name, size, 0, visited, deadline, cancel);
            if (hit != null) {
                if (hit.sizeMatched) return hit;
                if (nameMatch == null) nameMatch = hit;
            }
        }
        return nameMatch;
    }

    /**
     * Copies this app staged in its own cache dirs (previous shares, editor
     * scratch files). Locating the "original" there would hand back our own
     * leftover temp copy.
     */
    private static boolean isOwnStagingDir(Context ctx, String path) {
        try {
            File cache = ctx.getCacheDir();
            if (cache != null && path.startsWith(cache.getAbsolutePath())) return true;
            for (File dir : ctx.getExternalCacheDirs()) {
                if (dir != null && path.startsWith(dir.getAbsolutePath())) return true;
            }
        } catch (Exception ignored) {
        }
        return false;
    }

    private static Hit searchDir(Context ctx, File dir, String name, long size, int depth,
                                 int[] visited, long deadline, Cancel cancel) {
        if (depth > DISK_WALK_MAX_DEPTH) return null;
        if (isCancelled(cancel) || System.currentTimeMillis() > deadline) return null;
        if (visited[0]++ > DISK_WALK_MAX_DIRS) return null;
        if (isOwnStagingDir(ctx, dir.getAbsolutePath())) return null;
        File[] children;
        try {
            children = dir.listFiles();
        } catch (Exception e) {
            return null;
        }
        if (children == null) return null;
        Hit nameMatch = null;
        for (File child : children) {
            if (isCancelled(cancel) || System.currentTimeMillis() > deadline) return nameMatch;
            try {
                if (child.isDirectory()) {
                    Hit found = searchDir(ctx, child, name, size, depth + 1, visited, deadline, cancel);
                    if (found != null) {
                        if (found.sizeMatched) return found;
                        if (nameMatch == null) nameMatch = found;
                    }
                } else if (child.getName().equals(name)) {
                    if (size > 0 && child.length() == size) {
                        if (MpTestLog.ENABLED) {
                            MpTestLog.log("share", "boundedWalk exact name=["
                                    + MpTestLog.escape(name) + "] size=" + size
                                    + " path=[" + MpTestLog.escape(child.getAbsolutePath()) + "]");
                        }
                        return new Hit(child.getAbsolutePath(), true);
                    }
                    // Among same-name guesses prefer the most recently modified
                    // file instead of whichever the walk stumbled on first.
                    if (nameMatch == null
                            || child.lastModified() > new File(nameMatch.path).lastModified()) {
                        nameMatch = new Hit(child.getAbsolutePath(), false);
                        if (MpTestLog.ENABLED) {
                            MpTestLog.log("share", "boundedWalk potential name=["
                                    + MpTestLog.escape(name) + "] size=" + size
                                    + " len=" + child.length()
                                    + " path=[" + MpTestLog.escape(nameMatch.path) + "]");
                        }
                    }
                }
            } catch (Exception ignored) {
            }
        }
        return nameMatch;
    }

    private static List<String> candidateRoots(Context ctx) {
        Set<String> roots = new LinkedHashSet<>();
        try {
            File external = Environment.getExternalStorageDirectory();
            if (external != null) {
                for (String dir : LIKELY_DIRS) {
                    roots.add(new File(external, dir).getAbsolutePath());
                }
                roots.add(external.getAbsolutePath());
            }
        } catch (Exception ignored) {
        }
        try {
            for (File dir : ctx.getExternalFilesDirs(null)) {
                if (dir == null) continue;
                File storage = dir;
                for (int i = 0; i < 4 && storage != null; i++) storage = storage.getParentFile();
                if (storage != null && !storage.getAbsolutePath().startsWith("/storage/Android")) {
                    for (String rel : LIKELY_DIRS) {
                        roots.add(new File(storage, rel).getAbsolutePath());
                    }
                }
            }
        } catch (Exception ignored) {
        }
        return new ArrayList<>(roots);
    }

    // ------------------------------------------------------------------ helpers

    private static void fillMeta(Context ctx, Uri uri, Result r) {
        String[] projection = {
                OpenableColumns.DISPLAY_NAME,
                OpenableColumns.SIZE,
        };
        try (Cursor c = ctx.getContentResolver().query(uri, projection, null, null, null)) {
            if (c != null && c.moveToFirst()) {
                int nameIdx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                if (nameIdx >= 0) r.displayName = c.getString(nameIdx);
                int sizeIdx = c.getColumnIndex(OpenableColumns.SIZE);
                if (sizeIdx >= 0 && !c.isNull(sizeIdx)) {
                    long s = c.getLong(sizeIdx);
                    if (s > 0) r.size = s;
                }
            }
        } catch (Exception ignored) {
        }
        if (r.displayName == null || r.displayName.isEmpty()) {
            try {
                String last = uri.getLastPathSegment();
                if (last != null) r.displayName = new File(last).getName();
            } catch (Exception ignored) {
            }
        }
        MpTestLog.log("share", "received meta uri=["
                + MpTestLog.escape(String.valueOf(uri))
                + "] name=[" + MpTestLog.escape(r.displayName)
                + "] size=" + r.size);
    }

    /**
     * Records the path and classifies protected trees: anything the app uid
     * cannot actually read/open under /data or another app's Android/data|obb
     * is only locatable with an elevated backend — otherwise it is reported as
     * inaccessible instead of pretending a local FUSE check could read it.
     */
    private static boolean accept(Context ctx, String path, Result r) {
        if (path == null || path.isEmpty()) return false;
        boolean protectedPath = isProtected(ctx, path);
        try {
            File f = new File(path);
            if (isDirectlyAccessible(f)) {
                boolean parentBlocked = protectedPath && f.getParentFile() != null
                        && f.getParentFile().list() == null;
                if (!parentBlocked) {
                    r.path = path;
                    r.needsElevated = false;
                    r.inaccessible = false;
                    MpTestLog.log("share", "accept direct path=["
                            + MpTestLog.escape(path)
                            + "] protectedPath=" + protectedPath);
                    return true;
                }
            }
        } catch (Exception ignored) {
        }
        boolean elevated = false;
        try {
            elevated = PrivilegeManager.Files.fileOpsOn(ctx);
        } catch (Exception ignored) {
        }
        if (elevated) {
            try {
                if (PrivilegeManager.Files.elevatedExists(ctx, path)) {
                    r.path = path;
                    r.needsElevated = true;
                    r.inaccessible = false;
                    MpTestLog.log("share", "accept elevated path=["
                            + MpTestLog.escape(path)
                            + "] protectedPath=" + protectedPath);
                    return true;
                }
            } catch (Exception ignored) {
            }
        }
        if (protectedPath && !elevated) {
            // Remember the path so the UI can explain *why* locate is off,
            // but don't treat it as resolved.
            if (r.path == null) r.path = path;
            r.needsElevated = true;
            r.inaccessible = true;
            MpTestLog.log("share", "accept fail inaccessible path=["
                    + MpTestLog.escape(path) + "] elevated=" + elevated);
        } else {
            MpTestLog.log("share", "accept fail path=["
                    + MpTestLog.escape(path)
                    + "] protectedPath=" + protectedPath
                    + " elevated=" + elevated);
        }
        return false;
    }

    private static boolean isDirectlyAccessible(File f) {
        if (f == null) return false;
        try {
            if (!f.exists()) return false;
            if (f.isDirectory()) {
                return f.list() != null;
            }
            if (f.isFile()) {
                try (InputStream in = new FileInputStream(f)) {
                    return true;
                }
            }
            return f.canRead();
        } catch (Exception ignored) {
            return false;
        }
    }

    private static boolean isProtected(Context ctx, String path) {
        if (path == null || path.isEmpty()) return false;
        if (path.startsWith("/data/")
                || path.equals("/data")
                || path.startsWith("/config/")
                || path.startsWith("/sys/")
                || path.startsWith("/proc/")) {
            return true;
        }
        String normalized = path;
        while (normalized.length() > 1 && normalized.endsWith("/")) {
            normalized = normalized.substring(0, normalized.length() - 1);
        }
        String lower = normalized.toLowerCase(Locale.ROOT);
        return isProtectedScopedSegment(ctx, normalized, lower, "/android/data")
                || isProtectedScopedSegment(ctx, normalized, lower, "/android/obb");
    }

    private static boolean isProtectedScopedSegment(Context ctx, String path, String lower, String marker) {
        if (lower.endsWith(marker)) return true;
        int idx = lower.indexOf(marker + "/");
        if (idx < 0) return false;
        int pkgStart = idx + marker.length() + 1;
        int nextSlash = path.indexOf('/', pkgStart);
        String pkg = nextSlash >= 0 ? path.substring(pkgStart, nextSlash) : path.substring(pkgStart);
        if (pkg.isEmpty()) return true;
        String ownPkg = ctx != null ? ctx.getPackageName() : null;
        return ownPkg == null || ownPkg.isEmpty() || !ownPkg.equals(pkg);
    }

    /** Canonical form of a path, or the absolute form when canonicalization fails. */
    private static String canonical(String path) {
        try {
            return new File(path).getCanonicalPath();
        } catch (Exception e) {
            return new File(path).getAbsolutePath();
        }
    }

    /** True when the canonical path equals the root or stays under it. */
    private static boolean isUnderRoot(String path, String root) {
        if (path == null || root == null) return false;
        String p = canonical(path);
        String r = canonical(root);
        if ("/".equals(r)) return p.startsWith("/");
        return p.equals(r) || p.startsWith(r + "/");
    }

    /** True when the path sits inside a shared-storage volume. */
    private static boolean isUnderStorageRoot(String path) {
        if (path == null || path.isEmpty()) return false;
        String p = canonical(path);
        return p.startsWith("/storage/") || p.startsWith("/data/media/");
    }

    /**
     * False only on a proven size mismatch. An unreadable length (protected
     * tree, FUSE placeholder) proves nothing and stays consistent.
     */
    private static boolean sizeConsistent(String path, Result r) {
        if (path == null || r == null || r.size <= 0) return true;
        try {
            File f = new File(path);
            long len = f.length();
            return len <= 0 || len == r.size;
        } catch (Exception e) {
            return true;
        }
    }

    private static boolean isCancelled(Cancel cancel) {
        try {
            return cancel != null && cancel.isCancelled();
        } catch (Exception e) {
            return true;
        }
    }
}
