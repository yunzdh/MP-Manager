package io.github.abdurazaaqmohammed.mcp;


import io.github.abdurazaaqmohammed.data.prefs.UiPrefs;
import io.github.abdurazaaqmohammed.util.misc.MpTestLog;


import android.content.Context;
import android.content.SharedPreferences;
import android.text.TextUtils;

import androidx.preference.PreferenceManager;

import java.io.File;
import java.util.UUID;


/** Preferences for the MCP service (port, home folder, auth token, path rules). */
public final class McpPrefs {

    public static final int DEFAULT_PORT = 8787;

    private McpPrefs() {
    }

    private static SharedPreferences prefs(Context context) {
        return PreferenceManager.getDefaultSharedPreferences(context);
    }

    public static int getPort(Context context) {
        return prefs(context).getInt("mcp_port", DEFAULT_PORT);
    }

    public static void setPort(Context context, int port) {
        prefs(context).edit().putInt("mcp_port", port).apply();
    }

    /** Home folder: base for relative paths and default output location (MT-style). */
    public static File getHome(Context context) {
        String saved = prefs(context).getString("mcp_home", null);
        return TextUtils.isEmpty(saved) ? new File(UiPrefs.appPathDir(context, UiPrefs.defaultAppDir()), "mcp") : new File(saved);
    }

    public static void setHome(Context context, String path) {
        prefs(context).edit().putString("mcp_home", path).apply();
    }

    /**
     * Bearer-token auth defaults ON: the server binds all interfaces when
     * auth is on, so a no-auth default would expose the file tools to the
     * whole LAN. Turning auth off explicitly binds loopback only instead
     * (see McpServerService). The token is shown in the settings UI.
     */
    public static boolean authEnabled(Context context) {
        return prefs(context).getBoolean("mcp_auth_enabled", true);
    }

    public static void setAuthEnabled(Context context, boolean enabled) {
        boolean previous = authEnabled(context);
        prefs(context).edit().putBoolean("mcp_auth_enabled", enabled).apply();
        if (previous != enabled) {
            MpTestLog.log("mcp", "auth state changed enabled=" + enabled);
        }
    }

    /** No upgrade notice needed. */
    public static final int AUTH_NOTICE_NONE = 0;
    /** Auth was never set explicitly, so the new default turned it on. */
    public static final int AUTH_NOTICE_TURNED_ON = 1;
    /** Auth was explicitly off; it now also restricts the bind to loopback. */
    public static final int AUTH_NOTICE_LOOPBACK = 2;

    /**
     * One-time notice for users who used MCP before auth defaulted on.
     * Prior use is inferred from any pre-existing MCP preference; a fresh
     * install (no MCP keys at all) needs no notice. Call before anything
     * creates the token, or every first visit would look like prior use.
     * Consumes the notice: later calls return {@link #AUTH_NOTICE_NONE}.
     */
    public static int consumeAuthUpgradeNotice(Context context) {
        SharedPreferences p = prefs(context);
        if (p.getBoolean("mcp_auth_notice_shown", false)) return AUTH_NOTICE_NONE;
        boolean priorUse = p.contains("mcp_token") || p.contains("mcp_auto_start")
                || p.contains("mcp_port") || p.contains("mcp_home")
                || p.contains("mcp_rules");
        p.edit().putBoolean("mcp_auth_notice_shown", true).apply();
        if (!priorUse) return AUTH_NOTICE_NONE;
        if (!p.contains("mcp_auth_enabled")) {
            // Make the new default explicit so the state is unambiguous.
            p.edit().putBoolean("mcp_auth_enabled", true).apply();
            MpTestLog.log("mcp", "auth state changed enabled=true reason=upgrade-default");
            return AUTH_NOTICE_TURNED_ON;
        }
        return p.getBoolean("mcp_auth_enabled", true)
                ? AUTH_NOTICE_NONE : AUTH_NOTICE_LOOPBACK;
    }

    /** Start the MCP service automatically when the main screen opens. */
    public static boolean isAutoStartEnabled(Context context) {
        return prefs(context).getBoolean("mcp_auto_start", false);
    }

    public static void setAutoStartEnabled(Context context, boolean enabled) {
        prefs(context).edit().putBoolean("mcp_auto_start", enabled).apply();
    }

    public static String getToken(Context context) {
        String token = prefs(context).getString("mcp_token", null);
        if (token == null || token.isEmpty()) {
            token = UUID.randomUUID().toString().replace("-", "");
            prefs(context).edit().putString("mcp_token", token).apply();
            MpTestLog.log("mcp", "token created");
        }
        return token;
    }

    public static void regenerateToken(Context context) {
        prefs(context).edit().putString("mcp_token", UUID.randomUUID().toString().replace("-", "")).apply();
        MpTestLog.log("mcp", "token rotated");
    }

    /** Ordered path rules, first match wins. Serialized as a JSON array of {path, mode}. */
    public static String getRulesJson(Context context) {
        return prefs(context).getString("mcp_rules", "[]");
    }

    public static void setRulesJson(Context context, String json) {
        prefs(context).edit().putString("mcp_rules", json).apply();
    }
}
