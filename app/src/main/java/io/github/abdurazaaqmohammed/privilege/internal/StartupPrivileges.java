package io.github.abdurazaaqmohammed.privilege.internal;

import io.github.abdurazaaqmohammed.privilege.internal.RootManager;

import io.github.abdurazaaqmohammed.privilege.internal.ShizukuManager;

import android.app.Activity;
import android.content.SharedPreferences;
import android.os.Handler;
import androidx.preference.PreferenceManager;

import io.github.abdurazaaqmohammed.MPManager.R;
import io.github.abdurazaaqmohammed.privilege.internal.ShizukuShell;
import io.github.abdurazaaqmohammed.data.prefs.WorkingModePrefs;
import io.github.codehasan.colorpicker.extensions.Extensions;
import rikka.shizuku.Shizuku;

/**
 * Startup privilege handling (root / Shizuku working mode).
 *
 * <p>Everything here is opt-in: the {@code startup_request_root} /
 * {@code startup_request_shell} toggles default to off, so a fresh install
 * never prompts for privileges and the working mode is left exactly as the
 * user last chose.</p>
 */
public final class StartupPrivileges {

    private StartupPrivileges() {
    }

    /** Warms the Shizuku shell binder when the startup-shell toggle allows it. */
    public static void warmShell(Activity activity) {
        SharedPreferences prefs = PreferenceManager.getDefaultSharedPreferences(activity);
        if (prefs.getBoolean("startup_request_shell", false)) {
            ShizukuShell.warmUp(activity);
        }
    }

    /**
     * Applies the startup toggles and kicks the root namespace probe.
     *
     * @param refreshSidebar re-renders the sidebar once a mode change took effect
     */
    public static void apply(Activity activity, Handler handler, Runnable refreshSidebar) {
        SharedPreferences prefs = PreferenceManager.getDefaultSharedPreferences(activity);
        if (WorkingModePrefs.getConfigured(activity) == WorkingModePrefs.WorkingMode.AUTO) {
            applyAuto(activity, handler, refreshSidebar, prefs);
            return;
        }
        boolean reqRoot = prefs.getBoolean("startup_request_root", false);
        boolean reqShell = prefs.getBoolean("startup_request_shell", false);
        if (!reqRoot && !reqShell) return; // silent start: no privilege prompts
        RootManager rm = RootManager.getInstance(activity);

        boolean gotRoot = false;
        if (reqRoot) {
            if (rm.autoEnableRootIfAvailable()) {
                gotRoot = true;
                handler.post(() -> {
                    try {
                        Extensions.showMessage(activity, R.string.root_detected_enabled);
                        refreshSidebar.run();
                    } catch (Exception ignored) {
                    }
                });
            } else if (rm.isRootMode()) {
                gotRoot = true;
            }
        }

        if (!gotRoot) {
            if (reqShell) {
                if (ShizukuManager.hasPermission() || Shizuku.pingBinder()) {
                    rm.setWorkingMode(WorkingModePrefs.WorkingMode.SHIZUKU);
                    handler.post(refreshSidebar);
                }
            } else {
                rm.setWorkingMode(WorkingModePrefs.WorkingMode.NON_ROOT);
            }
        }
        try {
            rm.kickNsProbe();
        } catch (Exception ignored) {
        }
    }

    /**
     * Default mode: probe root; if granted the effective mode becomes ROOT,
     * otherwise it silently stays NON_ROOT (nothing is persisted, so the next
     * launch tries root again).
     */
    private static void applyAuto(Activity activity, Handler handler, Runnable refreshSidebar,
                                  SharedPreferences prefs) {
        RootManager rm = RootManager.getInstance(activity);
        boolean ok;
        try {
            ok = rm.isRootAvailable();
        } catch (Exception e) {
            ok = false;
        }
        if (ok) {
            if (!prefs.contains("root_file_ops")) {
                prefs.edit().putBoolean("root_file_ops", true).apply();
            }
            final boolean firstTime = !prefs.getBoolean("auto_root_notified", false);
            if (firstTime) prefs.edit().putBoolean("auto_root_notified", true).apply();
            handler.post(() -> {
                try {
                    if (firstTime) Extensions.showMessage(activity, R.string.root_detected_enabled);
                    refreshSidebar.run();
                } catch (Exception ignored) {
                }
            });
        }
        try {
            rm.kickNsProbe();
        } catch (Exception ignored) {
        }
    }
}
