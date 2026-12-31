package io.github.abdurazaaqmohammed.util.misc;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.Signature;
import android.os.Build;
import android.content.res.Resources;
import android.os.Environment;
import android.widget.Toast;

import androidx.preference.PreferenceManager;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;

import io.github.abdurazaaqmohammed.MPManager.R;
import io.github.abdurazaaqmohammed.feature.apk.InstallUtil;

/**
 * Optional update prompt backed by the maintainer's own GitHub releases.
 * Never forced: the dialog can always be dismissed.
 */
public final class UpdateChecker {
    private static final String PREF_LAST_CHECK = "mp_update_last_check";
    private static final long CHECK_INTERVAL_MS = 24L * 60 * 60 * 1000;
    private static final String LATEST_URL =
            "https://api.github.com/repos/yunzdh/MP-Manager/releases/latest";

    private UpdateChecker() {
    }

    public static void checkOnStartup(Activity activity, Resources rss) {
        SharedPreferences prefs = PreferenceManager.getDefaultSharedPreferences(activity);
        long now = System.currentTimeMillis();
        if (now - prefs.getLong(PREF_LAST_CHECK, 0) < CHECK_INTERVAL_MS) return;
        check(activity, rss, false);
    }

    public static void checkManually(Activity activity, Resources rss) {
        check(activity, rss, true);
    }

    private static void check(Activity activity, Resources rss, boolean manual) {
        new Thread(() -> {
            try {
                JSONObject release = new JSONObject(fetch(LATEST_URL));
                PreferenceManager.getDefaultSharedPreferences(activity).edit()
                        .putLong(PREF_LAST_CHECK, System.currentTimeMillis()).apply();
                String tag = release.optString("tag_name", "");
                String latest = tag.startsWith("v") ? tag.substring(1) : tag;
                String current = activity.getPackageManager()
                        .getPackageInfo(activity.getPackageName(), 0).versionName;
                if (current == null || compareVersions(latest, current) <= 0) {
                    if (manual) toast(activity, rss.getString(R.string.update_up_to_date));
                    return;
                }
                String apkUrl = null;
                String apkName = null;
                JSONArray assets = release.optJSONArray("assets");
                if (assets != null) {
                    for (int i = 0; i < assets.length(); i++) {
                        JSONObject asset = assets.getJSONObject(i);
                        String name = asset.optString("name", "");
                        if (name.endsWith(".apk")) {
                            apkName = name;
                            apkUrl = asset.optString("browser_download_url", null);
                            break;
                        }
                    }
                }
                if (apkUrl == null) return;
                String url = apkUrl;
                String name = apkName;
                activity.runOnUiThread(() -> {
                    if (activity.isFinishing() || activity.isDestroyed()) return;
                    new AlertDialog.Builder(activity)
                            .setTitle(rss.getString(R.string.update_available_title))
                            .setMessage(rss.getString(R.string.update_available_message, latest, current))
                            .setPositiveButton(rss.getString(R.string.update_now),
                                    (d, w) -> downloadAndInstall(activity, rss, url, name))
                            .setNegativeButton(rss.getString(R.string.update_later), null)
                            .show();
                });
            } catch (Exception ignored) {
                // Automatic checks must never disturb normal use; a failed
                // check does not record the time, so the next launch retries.
                if (manual) toast(activity, rss.getString(R.string.update_check_failed));
            }
        }, "mp-update-check").start();
    }

    private static void toast(Activity activity, String message) {
        activity.runOnUiThread(() -> {
            if (!activity.isFinishing() && !activity.isDestroyed()) {
                Toast.makeText(activity, message, Toast.LENGTH_SHORT).show();
            }
        });
    }

    private static void downloadAndInstall(Activity activity, Resources rss, String url, String name) {
        Toast.makeText(activity, rss.getString(R.string.update_downloading), Toast.LENGTH_SHORT).show();
        new Thread(() -> {
            try {
                File dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
                if (!dir.exists()) dir.mkdirs();
                File out = new File(dir, name);
                HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
                conn.setConnectTimeout(15000);
                conn.setReadTimeout(60000);
                conn.setInstanceFollowRedirects(true);
                try (InputStream in = conn.getInputStream();
                     FileOutputStream fos = new FileOutputStream(out)) {
                    byte[] buf = new byte[65536];
                    int n;
                    while ((n = in.read(buf)) > 0) fos.write(buf, 0, n);
                }
                if (!verifyPackage(activity, out)) {
                    activity.runOnUiThread(() -> Toast.makeText(activity,
                            rss.getString(R.string.update_download_failed), Toast.LENGTH_LONG).show());
                    return;
                }
                activity.runOnUiThread(() -> {
                    if (!activity.isFinishing() && !activity.isDestroyed()) {
                        InstallUtil.installApk(activity, out);
                    }
                });
            } catch (Exception e) {
                activity.runOnUiThread(() -> Toast.makeText(activity,
                        rss.getString(R.string.update_download_failed), Toast.LENGTH_LONG).show());
            }
        }, "mp-update-download").start();
    }

    /** Only install a package with our package name and signing certificate. */
    private static boolean verifyPackage(Activity activity, File apk) {
        try {
            PackageManager pm = activity.getPackageManager();
            int flags = Build.VERSION.SDK_INT >= 28
                    ? PackageManager.GET_SIGNING_CERTIFICATES : PackageManager.GET_SIGNATURES;
            PackageInfo archive = pm.getPackageArchiveInfo(apk.getAbsolutePath(), flags);
            if (archive == null || !activity.getPackageName().equals(archive.packageName)) return false;
            PackageInfo current = pm.getPackageInfo(activity.getPackageName(), flags);
            Signature[] a = signatures(archive);
            Signature[] b = signatures(current);
            if (a == null || b == null || a.length != b.length) return false;
            for (Signature s : a) {
                boolean found = false;
                for (Signature o : b) if (s.equals(o)) { found = true; break; }
                if (!found) return false;
            }
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    private static Signature[] signatures(PackageInfo info) {
        if (Build.VERSION.SDK_INT >= 28 && info.signingInfo != null) {
            return info.signingInfo.getApkContentsSigners();
        }
        return info.signatures;
    }

    private static String fetch(String url) throws Exception {
        HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
        conn.setConnectTimeout(10000);
        conn.setReadTimeout(15000);
        conn.setRequestProperty("Accept", "application/vnd.github+json");
        try (InputStream in = conn.getInputStream()) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    static int compareVersions(String a, String b) {
        String[] pa = a.split("\\.");
        String[] pb = b.split("\\.");
        for (int i = 0; i < Math.max(pa.length, pb.length); i++) {
            int va = i < pa.length ? parsePart(pa[i]) : 0;
            int vb = i < pb.length ? parsePart(pb[i]) : 0;
            if (va != vb) return Integer.compare(va, vb);
        }
        return 0;
    }

    private static int parsePart(String s) {
        int end = 0;
        while (end < s.length() && Character.isDigit(s.charAt(end))) end++;
        if (end == 0) return 0;
        try {
            return Integer.parseInt(s.substring(0, end));
        } catch (NumberFormatException e) {
            return 0;
        }
    }
}
