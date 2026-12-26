package io.github.abdurazaaqmohammed.data.prefs;

import android.content.Context;
import android.content.SharedPreferences;

import androidx.preference.PreferenceManager;

/**
 * The user's privilege channel switches — the standardized multi-channel
 * model that replaces the single {@code working_mode} dropdown.
 *
 * <p>The three channels can coexist (Root &gt; Dhizuku &gt; Shizuku is the
 * routing priority; see the backends' {@code priorityFor}). Each switch is
 * the user's intent for that channel; the per-channel authorization state
 * (su available, Shizuku granted, Dhizuku granted) stays with each backend.</p>
 *
 * <p>Legacy compatibility: dozens of pre-existing call sites read
 * {@link WorkingModePrefs}. That value is now a derived mirror
 * ({@link #deriveLegacyMode}) so those readers keep working unchanged; new
 * code should read the channel switches instead.</p>
 *
 * <p>Future channels: add an enum value here, a backend with {@code
 * priorityFor}, a Registry.register line in App, and a settings card. No
 * consumer changes.</p>
 */
public final class PrivilegeChannelPrefs {

    private static final String KEY_ROOT = "root_channel_enabled";
    private static final String KEY_DHIZUKU = "dhizuku_channel_enabled";
    private static final String KEY_SHIZUKU = "shizuku_channel_enabled";
    private static final String KEY_MIGRATED = "privilege_channels_migrated";

    /**
     * Root channel mode (MP): "auto" (default) or "off". Auto means: use
     * root when su is available, else fall back to non-root silently.
     * It replaces the old on/off root switch, so an old stored "off"
     * does not keep root disabled after the update.
     */
    private static final String KEY_ROOT_MODE = "root_channel_mode";
    public static final String ROOT_MODE_AUTO = "auto";
    public static final String ROOT_MODE_OFF = "off";

    /**
     * Last definitive root probe result, published by RootManager.
     * Null = not probed yet. FALSE = no root, so auto falls back.
     */
    private static volatile Boolean rootDetected;

    /** RootManager publishes every definitive probe result (or null on reset). */
    public static void setRootDetected(Boolean detected) {
        rootDetected = detected;
    }

    /** True when the Root channel is "auto" (not switched off). */
    public static boolean isRootAuto(Context context) {
        return !ROOT_MODE_OFF.equals(prefs(context).getString(KEY_ROOT_MODE, ROOT_MODE_AUTO));
    }

    /** One privilege channel. Future channels extend this enum. */
    public enum Channel {
        ROOT(KEY_ROOT),
        DHIZUKU(KEY_DHIZUKU),
        SHIZUKU(KEY_SHIZUKU);

        public final String prefKey;

        Channel(String prefKey) {
            this.prefKey = prefKey;
        }
    }

    private PrivilegeChannelPrefs() {
    }

    /** True when the channel switch is on (read-through migrates once). */
    public static boolean enabled(Context context, Channel channel) {
        SharedPreferences prefs = prefs(context);
        migrateOnce(prefs);
        // Auto root is "on" only after a probe confirmed su works. Until
        // then (or with no su) every root gate stays closed, so no caller
        // routes file IO through root or blocks on an su probe.
        if (channel == Channel.ROOT) return isRootAuto(context) && Boolean.TRUE.equals(rootDetected);
        return prefs.getBoolean(channel.prefKey, false);
    }

    public static void setEnabled(Context context, Channel channel, boolean on) {
        SharedPreferences prefs = prefs(context);
        migrateOnce(prefs);
        SharedPreferences.Editor editor = prefs.edit().putBoolean(channel.prefKey, on);
        if (channel == Channel.ROOT) {
            editor.putString(KEY_ROOT_MODE, on ? ROOT_MODE_AUTO : ROOT_MODE_OFF);
        }
        editor.apply();
    }

    /**
     * One-time migration: seed the channel switches from the legacy
     * {@code working_mode} so upgrading users keep their root/Shizuku
     * configuration. Read-through, idempotent, and never overwrites an
     * explicit channel value (fresh installs skip it because no legacy key
     * exists).
     */
    static void migrateOnce(SharedPreferences prefs) {
        if (prefs.getBoolean(KEY_MIGRATED, false)) return;
        // Seeds and the migrated flag go out in ONE apply, flag last: a
        // process kill between two applies must never leave the flag set
        // with the channel seeds lost. Explicit pre-existing channel keys
        // win — migration seeds nothing when any channel key exists.
        SharedPreferences.Editor editor = prefs.edit();
        if (!prefs.contains(KEY_ROOT) && !prefs.contains(KEY_DHIZUKU) && !prefs.contains(KEY_SHIZUKU)) {
            String mode = prefs.getString("working_mode", null);
            if (WorkingModePrefs.WorkingMode.ROOT.key.equals(mode)) {
                editor.putBoolean(KEY_ROOT, true);
            } else if (WorkingModePrefs.WorkingMode.SHIZUKU.key.equals(mode)) {
                editor.putBoolean(KEY_SHIZUKU, true);
            }
            // non_root / absent / unknown legacy mode seeds nothing: every
            // channel stays off by default, as before migration.
        }
        editor.putBoolean(KEY_MIGRATED, true);
        editor.apply();
    }

    /**
     * The legacy mirror: ROOT wins over SHIZUKU (matching the new
     * Root &gt; Dhizuku &gt; Shizuku routing priority). Dhizuku has no
     * legacy slot, so a Dhizuku-only user reads as NON_ROOT in the legacy
     * paths — the Dhizuku channel is served through the registry-driven
     * {@code PrivilegeManager.shell()} instead.
     */
    public static WorkingModePrefs.WorkingMode deriveLegacyMode(Context context) {
        SharedPreferences prefs = prefs(context);
        migrateOnce(prefs);
        // Auto root counts as ROOT only after a probe confirmed su works.
        if (isRootAuto(context) && Boolean.TRUE.equals(rootDetected)) {
            return WorkingModePrefs.WorkingMode.ROOT;
        }
        if (prefs.getBoolean(KEY_SHIZUKU, false)) return WorkingModePrefs.WorkingMode.SHIZUKU;
        return WorkingModePrefs.WorkingMode.NON_ROOT;
    }

    /** Pure decision core for JVM tests: mirrors the legacy value from switches. */
    public static WorkingModePrefs.WorkingMode deriveLegacyMode(boolean root, boolean shizuku) {
        if (root) return WorkingModePrefs.WorkingMode.ROOT;
        if (shizuku) return WorkingModePrefs.WorkingMode.SHIZUKU;
        return WorkingModePrefs.WorkingMode.NON_ROOT;
    }

    private static SharedPreferences prefs(Context context) {
        return PreferenceManager.getDefaultSharedPreferences(context);
    }
}
