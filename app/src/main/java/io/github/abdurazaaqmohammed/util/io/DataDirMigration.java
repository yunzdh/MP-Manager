package io.github.abdurazaaqmohammed.util.io;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Log;

import androidx.preference.PreferenceManager;

import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.util.HashSet;
import java.util.Set;

import io.github.abdurazaaqmohammed.util.misc.MpTestLog;

/**
 * MT-Manager style single "app data directory": the recycle bin, extracted
 * APKs, keys and logs all live in fixed sub folders of one user-chosen
 * directory. Older builds let the recycle bin and the APK extract folder be
 * placed anywhere; this class folds the legacy recycle bin back into the data
 * directory without losing anything, and moves the data directory's own sub
 * folders when the user picks a new one.
 */
public final class DataDirMigration {

    private static final String TAG = "DataDirMigration";

    /** Maximum tree depth for a copy or a delete. The limit stops cycles. */
    private static final int MAX_DEPTH = 128;

    public static final String KEY_LEGACY_BIN = "recycle_bin_dir";
    public static final String KEY_LEGACY_EXTRACT = "apk_extract_dir";

    /** Sub folders of the data directory that belong to the app (besides the bin). */
    public static final String[] DATA_SUB_DIRS =
            {"Extracted APKs", "keys", "logs", "mcp", "dictionaries"};

    /**
     * Auto-backup files that live directly in the data directory root.
     * Names must match SettingsBackupHelper.AUTO_BACKUP_FILENAME and
     * AUTO_BACKUP_PREV_FILENAME.
     */
    private static final String[] DATA_ROOT_FILES =
            {"auto_settings_backup.json", "auto_settings_backup.prev.json"};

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
        String legacyBin = "";
        try {
            SharedPreferences prefs = PreferenceManager.getDefaultSharedPreferences(context);
            if (prefs.contains(KEY_LEGACY_EXTRACT)) {
                prefs.edit().remove(KEY_LEGACY_EXTRACT).apply();
            }
            legacyBin = trim(prefs.getString(KEY_LEGACY_BIN, ""));
            if (legacyBin.isEmpty()) {
                if (prefs.contains(KEY_LEGACY_BIN)) prefs.edit().remove(KEY_LEGACY_BIN).apply();
                return;
            }
            // Without shared-storage access the old folder just looks missing;
            // keep the pref so a later start can still move its items.
            if (FileUtils.doesNotHaveStoragePerm(context)) {
                File destPath = RecycleBin.binDirPath(context);
                MpTestLog.log("settings", "legacyBin migrate fail"
                        + " reason=no-storage-permission prefKept=true"
                        + " src=[" + MpTestLog.escape(legacyBin) + "]"
                        + " dest=[" + MpTestLog.escape(
                                destPath == null ? "" : destPath.getPath()) + "]");
                return;
            }
            File dest = RecycleBin.binDir(context);
            MpTestLog.log("settings", "legacyBin migrate start"
                    + " src=[" + MpTestLog.escape(legacyBin) + "]"
                    + " dest=[" + MpTestLog.escape(
                            dest == null ? "" : dest.getPath()) + "]");
            Result r = RecycleBin.mergeBin(new File(legacyBin), dest, true);
            if (r.failed == 0) {
                prefs.edit().remove(KEY_LEGACY_BIN).apply();
                MpTestLog.log("settings", "legacyBin migrate success moved=" + r.moved
                        + " failed=0"
                        + " src=[" + MpTestLog.escape(legacyBin) + "]"
                        + " dest=[" + MpTestLog.escape(
                                dest == null ? "" : dest.getPath()) + "]");
            } else {
                MpTestLog.log("settings", "legacyBin migrate fail moved=" + r.moved
                        + " failed=" + r.failed
                        + " reason=merge-failed prefKept=true"
                        + " src=[" + MpTestLog.escape(legacyBin) + "]"
                        + " dest=[" + MpTestLog.escape(
                                dest == null ? "" : dest.getPath()) + "]");
            }
        } catch (Throwable ignored) {
            MpTestLog.log("settings", "legacyBin migrate fail reason=exception "
                    + ignored.getClass().getSimpleName()
                    + " msg=[" + MpTestLog.escape(
                            String.valueOf(ignored.getMessage())) + "]"
                    + " src=[" + MpTestLog.escape(legacyBin) + "]");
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
        if (!newDir.isDirectory() && !newDir.mkdirs()) {
            // Without a target folder nothing can move. Count it so the
            // caller keeps the old directory instead of switching blind.
            Log.w(TAG, "Cannot create new data directory: " + newDir);
            MpTestLog.log("settings", "dataDir migrate fail"
                    + " reason=cannot-create-dest"
                    + " src=[" + MpTestLog.escape(oldDir.getPath()) + "]"
                    + " dest=[" + MpTestLog.escape(newDir.getPath()) + "]");
            total.failed++;
            return total;
        }

        Result bin = RecycleBin.mergeBin(new File(oldDir, RecycleBin.BIN_DIR_NAME),
                new File(newDir, RecycleBin.BIN_DIR_NAME), false);
        total.moved += bin.moved;
        total.failed += bin.failed;

        if (everything) {
            for (String sub : DATA_SUB_DIRS) {
                File src = new File(oldDir, sub);
                if (!lexists(src)) continue;
                if (isSymlink(src) || !src.isDirectory()) {
                    // WARNING: A link can point outside the data directory.
                    // Do not merge through the link. Keep the source intact.
                    Log.w(TAG, "Refuse to move linked or non-folder sub dir: " + src);
                    MpTestLog.log("settings", "dataDir migrate item fail"
                            + " reason=linked-or-nonfolder-subdir"
                            + " src=[" + MpTestLog.escape(src.getPath()) + "]"
                            + " dest=[" + MpTestLog.escape(
                                    new File(newDir, sub).getPath()) + "]");
                    total.failed++;
                    continue;
                }
                Result r = moveChildren(src, new File(newDir, sub), newDir);
                total.moved += r.moved;
                total.failed += r.failed;
            }
            for (String name : DATA_ROOT_FILES) {
                File src = new File(oldDir, name);
                if (!lexists(src)) continue;
                if (isSymlink(src) || !src.isFile()) {
                    Log.w(TAG, "Refuse to move linked or non-file data file: " + src);
                    MpTestLog.log("settings", "dataDir migrate item fail"
                            + " reason=linked-or-nonfile-data-file"
                            + " src=[" + MpTestLog.escape(src.getPath()) + "]"
                            + " dest=[" + MpTestLog.escape(
                                    new File(newDir, name).getPath()) + "]");
                    total.failed++;
                    continue;
                }
                if (moveOne(src, freeTarget(new File(newDir, name)))) total.moved++;
                else total.failed++;
            }
        }
        return total;
    }

    /** Merges every child of {@code src} into {@code dst}; name clashes get a free name. */
    public static Result moveChildren(File src, File dst, File skip) {
        return moveChildren(src, dst, skip, 0);
    }

    private static Result moveChildren(File src, File dst, File skip, int depth) {
        Result res = new Result();
        if (depth > MAX_DEPTH) {
            // Deep trees must fail loudly, not overflow the stack.
            Log.w(TAG, "Merge depth limit reached: " + src);
            res.failed++;
            return res;
        }
        if (src == null || dst == null || samePath(src, dst)) return res;
        if (isSymlink(src) || isSymlink(dst)) {
            // WARNING: A link can point outside the data directory.
            // Do not merge through the link. Keep the source intact.
            Log.w(TAG, "Refuse to merge through a link: " + src + " -> " + dst);
            res.failed++;
            return res;
        }
        if (!src.isDirectory()) {
            if (lexists(src)) res.failed++;
            return res;
        }
        // Never move a folder into its own sub tree. Report the failure.
        // A silent success strands the data in the old directory.
        if (isSameOrAncestor(src, dst)) {
            Log.w(TAG, "Refuse to move a folder into itself: " + src + " -> " + dst);
            res.failed++;
            return res;
        }
        if (!dst.isDirectory() && !dst.mkdirs()) {
            res.failed++;
            return res;
        }
        File[] kids = src.listFiles();
        if (kids == null) {
            Log.w(TAG, "Cannot list folder: " + src);
            res.failed++;
            return res;
        }
        for (File k : kids) {
            if (skip != null && isSameOrAncestor(k, skip)) {
                // The destination sits inside this child, so the child
                // cannot move. Count it: a silent skip would strand the
                // whole subtree while the caller switches directories.
                Log.w(TAG, "Destination inside child, left behind: " + k);
                res.failed++;
                continue;
            }
            File target = new File(dst, k.getName());
            // Merge real folders only. Move a link as a link.
            if (!isSymlink(k) && k.isDirectory()
                    && !isSymlink(target) && target.isDirectory()) {
                Result r = moveChildren(k, target, skip, depth + 1);
                res.moved += r.moved;
                res.failed += r.failed;
                continue;
            }
            target = freeTarget(target);
            if (moveOne(k, target)) res.moved++;
            else res.failed++;
        }
        deleteIfEmpty(src);
        return res;
    }

    /** Returns a free name. A broken link also counts as a used name. */
    private static File freeTarget(File target) {
        if (!lexists(target)) return target;
        String name = target.getName();
        int dot = name.lastIndexOf('.');
        String base = dot > 0 ? name.substring(0, dot) : name;
        String ext = dot > 0 ? name.substring(dot) : "";
        for (int i = 1; ; i++) {
            File candidate = new File(target.getParentFile(), base + "_" + i + ext);
            if (!lexists(candidate)) return candidate;
        }
    }

    /** rename(2) first, copy + delete as fallback (different mount points). */
    static boolean moveOne(File src, File dst) {
        try {
            if (src == null || dst == null || !lexists(src)) return false;
            if (lexists(dst)) {
                // Do not overwrite the target. The caller picks a free name.
                Log.w(TAG, "Refuse to overwrite target: " + dst);
                return false;
            }
            if (isSameOrAncestor(src, dst)) {
                Log.w(TAG, "Refuse to move into itself: " + src + " -> " + dst);
                return false;
            }
            File parent = dst.getParentFile();
            if (parent != null && !parent.isDirectory()) //noinspection ResultOfMethodCallIgnored
                parent.mkdirs();
            long lm = src.lastModified();
            if (src.renameTo(dst)) {
                if (!lexists(src) && lexists(dst)) return true;
                Log.w(TAG, "Rename result is unclear: " + src + " -> " + dst);
                return false;
            }
            if (copyTree(src, dst, 0, new HashSet<>())) {
                if (lm > 0 && !isSymlink(dst)) //noinspection ResultOfMethodCallIgnored
                    dst.setLastModified(lm);
                // Delete the source only after a verified copy.
                // Report a failed delete. Do not claim a clean move.
                if (deleteTree(src, 0, new HashSet<>()) && !lexists(src)) return true;
                Log.w(TAG, "Copy is done but the source remains: " + src);
                return false;
            }
            // Only remove the partial copy; the source is untouched.
            // The target did not exist before the copy attempt.
            deleteTree(dst, 0, new HashSet<>());
        } catch (Exception e) {
            Log.w(TAG, "Move failed: " + src + " -> " + dst, e);
        }
        return false;
    }

    /**
     * Copies a tree without following links. The method recreates each link.
     * A link copy failure keeps the source intact and fails the item.
     */
    private static boolean copyTree(File src, File dst, int depth, Set<String> ancestors) {
        try {
            if (depth > MAX_DEPTH) {
                Log.w(TAG, "Copy depth limit reached: " + src);
                return false;
            }
            if (lexists(dst)) {
                // Do not write through an existing target or link.
                Log.w(TAG, "Copy target already exists: " + dst);
                return false;
            }
            if (isSymlink(src)) {
                Files.createSymbolicLink(dst.toPath(), Files.readSymbolicLink(src.toPath()));
                return isSymlink(dst);
            }
            if (src.isDirectory()) {
                String canon = norm(src);
                if (!ancestors.add(canon)) {
                    Log.w(TAG, "Copy cycle detected: " + src);
                    return false;
                }
                try {
                    File[] kids = src.listFiles();
                    if (kids == null) return false;
                    if (!dst.mkdirs() && !dst.isDirectory()) return false;
                    for (File k : kids) {
                        if (!copyTree(k, new File(dst, k.getName()), depth + 1, ancestors)) {
                            return false;
                        }
                    }
                    return true;
                } finally {
                    ancestors.remove(canon);
                }
            }
            if (!src.isFile()) {
                // Do not copy a special file. A copy can block or lose data.
                Log.w(TAG, "Refuse to copy a special file: " + src);
                return false;
            }
            FileUtils.copyFile(src, dst);
            //noinspection ResultOfMethodCallIgnored
            dst.setLastModified(src.lastModified());
            // Length alone cannot prove the copy. Compare content hashes
            // before the caller deletes the source.
            return dst.isFile() && !isSymlink(dst) && dst.length() == src.length()
                    && sameContent(src, dst);
        } catch (Exception e) {
            Log.w(TAG, "Copy failed: " + src + " -> " + dst, e);
            return false;
        }
    }

    /** True when both files hash to the same SHA-256 digest. */
    private static boolean sameContent(File a, File b) {
        try {
            return MessageDigest.isEqual(sha256(a), sha256(b));
        } catch (Exception e) {
            Log.w(TAG, "Cannot verify copy: " + a + " -> " + b, e);
            return false;
        }
    }

    private static byte[] sha256(File f) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        try (InputStream in = new FileInputStream(f)) {
            byte[] buf = new byte[64 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) md.update(buf, 0, n);
        }
        return md.digest();
    }

    /**
     * Deletes a tree without following links. The method deletes a link only.
     * The method returns false when an item remains.
     */
    private static boolean deleteTree(File f, int depth, Set<String> ancestors) {
        if (f == null) return false;
        if (depth > MAX_DEPTH) {
            Log.w(TAG, "Delete depth limit reached: " + f);
            return false;
        }
        if (isSymlink(f)) return f.delete() && !lexists(f);
        if (!f.exists()) return true;
        if (f.isDirectory()) {
            String canon = norm(f);
            if (!ancestors.add(canon)) {
                Log.w(TAG, "Delete cycle detected: " + f);
                return false;
            }
            try {
                File[] kids = f.listFiles();
                if (kids == null) {
                    Log.w(TAG, "Cannot list folder for delete: " + f);
                    return false;
                }
                boolean ok = true;
                for (File k : kids) {
                    if (!deleteTree(k, depth + 1, ancestors)) ok = false;
                }
                return ok && f.delete() && !lexists(f);
            } finally {
                ancestors.remove(canon);
            }
        }
        return f.delete() && !lexists(f);
    }

    /** True for a symbolic link. A check error counts as a link. */
    static boolean isSymlink(File f) {
        if (f == null) return false;
        try {
            return Files.isSymbolicLink(f.toPath());
        } catch (RuntimeException e) {
            Log.w(TAG, "Cannot check for a link: " + f, e);
            return true;
        }
    }

    /** True when the path exists. A broken link also counts. */
    private static boolean lexists(File f) {
        return f != null && (f.exists() || isSymlink(f));
    }

    static void deleteIfEmpty(File dir) {
        if (dir == null || isSymlink(dir) || !dir.isDirectory()) return;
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
