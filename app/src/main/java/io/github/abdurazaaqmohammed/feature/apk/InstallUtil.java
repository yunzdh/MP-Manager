package io.github.abdurazaaqmohammed.feature.apk;

import io.github.abdurazaaqmohammed.feature.apk.ApkInstallDialogHelper;


import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Build;
import android.provider.Settings;
import android.widget.Toast;

import io.github.abdurazaaqmohammed.MPManager.R;
import io.github.abdurazaaqmohammed.privilege.api.PrivilegeManager;

import androidx.core.content.FileProvider;

import java.io.File;
import java.util.List;

public class InstallUtil {

    /**
     * On Android 8+ the system installer refuses to run until the user
     * allows this app to install unknown apps. When that permission is
     * missing, prompt and open the per-app settings page instead of
     * launching an install that would silently fail; the user taps
     * install again after granting it.
     *
     * @return true when installation may proceed
     */
    public static boolean ensureUnknownAppInstallPermission(Context context) {
        if (context == null) return false;
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return true;
        if (context.getPackageManager().canRequestPackageInstalls()) return true;
        Toast.makeText(context,
                context.getResources().getString(R.string.install_unknown_apps_permission_required),
                Toast.LENGTH_LONG).show();
        Intent intent = new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:" + context.getPackageName()));
        if (!(context instanceof Activity)) {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        }
        try {
            context.startActivity(intent);
        } catch (Exception e) {
            try {
                Intent fallback = new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES);
                if (!(context instanceof Activity)) {
                    fallback.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                }
                context.startActivity(fallback);
            } catch (Exception ignored) {
            }
        }
        return false;
    }

    /** Privileged (Root/Shizuku) silent installs do not need the permission. */
    private static boolean mayInstallWithDialog(Activity activity) {
        return PrivilegeManager.Installer.isPrivilegedSilentReady(activity)
                || ensureUnknownAppInstallPermission(activity);
    }
    public static void installApk(Context context, File file) {
        if (!ensureUnknownAppInstallPermission(context)) return;
        Uri uri = Build.VERSION.SDK_INT < 24 ? Uri.fromFile(file) : FileProvider.getUriForFile(context, context.getPackageName() + ".provider", file);
        try {
            context.startActivity(new Intent(Intent.ACTION_INSTALL_PACKAGE)
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP)
                    .setData(uri));
        } catch (Exception e) {
            try {
                context.startActivity(new Intent(Intent.ACTION_VIEW)
                        .setDataAndType(uri, "application/vnd.android.package-archive")
                        .putExtra(Intent.EXTRA_NOT_UNKNOWN_SOURCE, true)
                        .setFlags(Intent.FLAG_ACTIVITY_CLEAR_TASK | Intent.FLAG_ACTIVITY_NEW_TASK)
                        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION));
            } catch (Exception e2) {
                uri = uri.toString().startsWith("content") ? Uri.fromFile(file) : FileProvider.getUriForFile(context, context.getPackageName() + ".provider", file);
                try {
                    context.startActivity(new Intent(Intent.ACTION_INSTALL_PACKAGE)
                        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP)
                        .setData(uri));
                } catch (Exception e3) {
                    context.startActivity(new Intent(Intent.ACTION_VIEW)
                            .setDataAndType(uri, "application/vnd.android.package-archive")
                            .putExtra(Intent.EXTRA_NOT_UNKNOWN_SOURCE, true)
                            .setFlags(Intent.FLAG_ACTIVITY_CLEAR_TASK | Intent.FLAG_ACTIVITY_NEW_TASK)
                            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION));
                }
            }
        }
    }

    public static void installApkWithDialog(Activity activity, File file) {
        if (activity.isFinishing() || activity.isDestroyed()) return;
        if (!mayInstallWithDialog(activity)) return;
        new ApkInstallDialogHelper(activity).installSingleApk(file);
    }

    public static void installSplitApksWithDialog(Activity activity, List<File> apkFiles, String archiveName) {
        if (activity.isFinishing() || activity.isDestroyed()) return;
        if (!mayInstallWithDialog(activity)) return;
        new ApkInstallDialogHelper(activity).installSplitApks(apkFiles, archiveName);
    }

    public static void installBatchApksWithDialog(Activity activity, List<File> apkFiles) {
        if (activity == null || activity.isFinishing() || activity.isDestroyed() || apkFiles == null || apkFiles.isEmpty()) {
            return;
        }
        if (!mayInstallWithDialog(activity)) return;
        new ApkInstallDialogHelper(activity).installBatchApks(apkFiles);
    }
}
