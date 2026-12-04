package io.github.abdurazaaqmohammed.data.prefs;

import android.content.Context;

import androidx.preference.PreferenceManager;

import io.github.abdurazaaqmohammed.privilege.internal.RootManager;

/**
 * The user's preferred working mode — a settings state, not a privilege
 * implementation detail. Stored in the default SharedPreferences under
 * "working_mode". Migrated from RootManager (S3).
 */
public final class WorkingModePrefs {

    private static final String PREF_KEY = "working_mode";

    public enum WorkingMode {
        /** Default: try root automatically, fall back to non-root when unavailable. */
        AUTO("auto", "Auto"),
        NON_ROOT("non_root", "Non-root"),
        ROOT("root", "Root"),
        SHIZUKU("shizuku", "Shizuku");
        // DHIZUKU slot lands with settings wiring (see PrivilegeManager.Backend)

        public final String key;
        public final String label;

        WorkingMode(String key, String label) {
            this.key = key;
            this.label = label;
        }
    }

    private WorkingModePrefs() {
    }

    /** The mode as configured by the user (may be {@link WorkingMode#AUTO}, the default). */
    public static WorkingMode getConfigured(Context context) {
        String mode = PreferenceManager.getDefaultSharedPreferences(context)
                .getString(PREF_KEY, WorkingMode.AUTO.key);
        if (WorkingMode.ROOT.key.equals(mode)) return WorkingMode.ROOT;
        if (WorkingMode.SHIZUKU.key.equals(mode)) return WorkingMode.SHIZUKU;
        if (WorkingMode.NON_ROOT.key.equals(mode)) return WorkingMode.NON_ROOT;
        return WorkingMode.AUTO;
    }

    /**
     * The effective mode. {@link WorkingMode#AUTO} is resolved to ROOT when root
     * access has been verified, otherwise to NON_ROOT. Never executes su.
     */
    public static WorkingMode get(Context context) {
        WorkingMode configured = getConfigured(context);
        if (configured != WorkingMode.AUTO) return configured;
        RootManager rm = RootManager.getInstance();
        return rm != null && Boolean.TRUE.equals(rm.peekRootAvailable())
                ? WorkingMode.ROOT : WorkingMode.NON_ROOT;
    }

    public static void set(Context context, WorkingMode mode) {
        PreferenceManager.getDefaultSharedPreferences(context)
                .edit()
                .putString(PREF_KEY, mode.key)
                .apply();
    }
}
