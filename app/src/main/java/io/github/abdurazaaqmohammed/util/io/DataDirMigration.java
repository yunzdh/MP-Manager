package io.github.abdurazaaqmohammed.util.io;

import android.content.Context;
import android.content.SharedPreferences;

import androidx.preference.PreferenceManager;

import java.io.File;

/**
 * MT-Manager style single "app data directory": the recycle bin, extracted
 * APKs, keys and logs all live in fixed sub folders of one user-chosen
 * directory. Older builds let the recycle bin and the APK extract folder be
 * placed anywhere; this class folds the legacy recycle bin back into the data
 * directory without losing anything, and moves the data directory's own sub
 * folders when the user picks a new one.
 */
public final class DataDirMigration {

    public static final String KEY_LEGACY_BIN = "recycle_bin_dir";
    public static final String KEY_LEGACY_EXTRACT = "apk_extract_dir";

    /** Sub folders of the data directory that belong to the app (besides the bin). */
    public static final String[] DATA_SUB_DIRS = {"Extracted APKs", "keys", "logs"};

    private DataDirMigration() {
    }

    /** Result counters for a move run. */
    public static final class Result {
        public int moved;
        public int failed;
    }

    /**
     * Folds the legacy custom recycle-bin location into the data directory.
     * Safe to call on every start: does nothing once the legacy pref is gone,
     * and keeps the pref (to retry later) while storage access is missing or
     * an item could not be moved. The legacy custom APK-extract folder is just
     * forgotten: files extracted there stay where they are.
     */
    public static synchronized void migrateLegacyLocations(Context context) {
        if (context == null) return;
        try {
            SharedPreferences prefs = PreferenceManager.getDefaultSharedPreferences(context);
            if (prefs.contains(KEY_LEGACY_EXTRACT)) {
                prefs.edit().remove(KEY_LEGACY_EXTRACT).apply();
            }
            String legacyBin = trim(prefs.getString(KEY_LEGACY_BIN, ""));
            if (legacyBin.isEmpty()) {
                if (prefs.contains(KEY_LEGACY_BIN)) prefs.edit().remove(KEY_LEGACY_BIN).apply();
                return;
            }
            // Without shared-storage access the old folder just looks missing;
            // keep the pref so a later start can still move its items.
            if (FileUtils.doesNotHaveStoragePerm(context)) return;
            Result r = RecycleBin.mergeBin(new File(legacyBin), RecycleBin.binDir(context), true);
            if (r.failed == 0) prefs.edit().remove(KEY_LEGACY_BIN).apply();
        } catch (Throwable ignored) {
        }
    }

    /**
     * Moves the app's content from the old data directory to {@code newDir}.
     * The recycle bin is always moved (with its restore metadata) so binned
     * items can still be restored and still expire. When {@code everything}
     * is true the other app sub folders ({@link #DATA_SUB_DIRS}) are merged
     * too. Unrelated files of the old directory are never touched.
     */
    public static synchronized Result moveDataDir(File oldDir, File newDir, boolean everything) {
        Result total = new Result();
        if (oldDir == null || newDir == null || samePath(oldDir, newDir)) return total;
        if (!newDir.isDirectory()) //noinspection ResultOfMethodCallIgnored
            newDir.mkdirs();

        Result bin = RecycleBin.mergeBin(new File(oldDir, RecycleBin.BIN_DIR_NAME),
                new File(newDir, RecycleBin.BIN_DIR_NAME), false);
        total.moved += bin.moved;
        total.failed += bin.failed;

        if (everything) {
            for (String sub : DATA_SUB_DIRS) {
                File src = new File(oldDir, sub);
                if (!src.isDirectory()) continue;
                Result r = moveChildren(src, new File(newDir, sub), newDir);
                total.moved += r.moved;
                total.failed += r.failed;
            }
        }
        return total;
    }

    /** Merges every child of {@code src} into {@code dst}; name clashes get a free name. */
    public static Result moveChildren(File src, File dst, File skip) {
        Result res = new Result();
        if (src == null || dst == null || !src.isDirectory() || samePath(src, dst)) return res;
        // Never move a folder into its own sub tree.
        if (isSameOrAncestor(src, dst)) return res;
        if (!dst.isDirectory() && !dst.mkdirs()) {
            res.failed++;
            return res;
        }
        File[] kids = src.listFiles();
        if (kids == null) return res;
        for (File k : kids) {
            if (skip != null && isSameOrAncestor(k, skip)) continue;
            File target = new File(dst, k.getName());
            if (k.isDirectory() && target.isDirectory()) {
                Result r = moveChildren(k, target, skip);
                res.moved += r.moved;
                res.failed += r.failed;
                continue;
            }
            if (target.exists()) target = FileUtils.getUnusedFile(target);
            if (moveOne(k, target)) res.moved++;
            else res.failed++;
        }
        deleteIfEmpty(src);
        return res;
    }

    /** rename(2) first, copy + delete as fallback (different mount points). */
    static boolean moveOne(File src, File dst) {
        try {
            File parent = dst.getParentFile();
            if (parent != null && !parent.isDirectory()) //noinspection ResultOfMethodCallIgnored
                parent.mkdirs();
            long lm = src.lastModified();
            if (src.renameTo(dst)) return true;
            if (copyTree(src, dst)) {
                if (lm > 0) //noinspection ResultOfMethodCallIgnored
                    dst.setLastModified(lm);
                deleteTree(src);
                return true;
            }
            // Only remove the partial copy; the source is untouched.
            if (!samePath(src, dst)) deleteTree(dst);
        } catch (Exception ignored) {
        }
        return false;
    }

    private static boolean copyTree(File src, File dst) {
        try {
            if (src.isDirectory()) {
                File[] kids = src.listFiles();
                if (kids == null) return false;
                if (!dst.isDirectory() && !dst.mkdirs()) return false;
                for (File k : kids) {
                    if (!copyTree(k, new File(dst, k.getName()))) return false;
                }
                return true;
            }
            FileUtils.copyFile(src, dst);
            //noinspection ResultOfMethodCallIgnored
            dst.setLastModified(src.lastModified());
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    private static void deleteTree(File f) {
        if (f == null || !f.exists()) return;
        File[] kids = f.isDirectory() ? f.listFiles() : null;
        if (kids != null) for (File k : kids) deleteTree(k);
        //noinspection ResultOfMethodCallIgnored
        f.delete();
    }

    static void deleteIfEmpty(File dir) {
        if (dir == null || !dir.isDirectory()) return;
        String[] left = dir.list();
        if (left == null) return;
        for (String n : left) {
            if (!".nomedia".equals(n)) return;
        }
        //noinspection ResultOfMethodCallIgnored
        new File(dir, ".nomedia").delete();
        //noinspection ResultOfMethodCallIgnored
        dir.delete();
    }

    public static boolean samePath(File a, File b) {
        return norm(a).equals(norm(b));
    }

    /** True when {@code maybeAncestor} equals {@code f} or contains it. */
    public static boolean isSameOrAncestor(File maybeAncestor, File f) {
        String a = norm(maybeAncestor);
        String b = norm(f);
        return a.equals(b) || b.startsWith(a.endsWith("/") ? a : a + "/");
    }

    private static String norm(File f) {
        String p;
        try {
            p = f.getCanonicalPath();
        } catch (Exception e) {
            p = f.getAbsolutePath();
        }
        if (p.startsWith("/sdcard")) p = "/storage/emulated/0" + p.substring("/sdcard".length());
        while (p.endsWith("/") && p.length() > 1) p = p.substring(0, p.length() - 1);
        return p;
    }

    private static String trim(String s) {
        return s == null ? "" : s.trim();
    }
}
