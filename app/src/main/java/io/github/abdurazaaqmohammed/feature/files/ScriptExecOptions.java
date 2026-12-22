package io.github.abdurazaaqmohammed.feature.files;

import android.content.Context;
import android.content.SharedPreferences;

import androidx.preference.PreferenceManager;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

/**
 * 脚本执行选项：执行模式（伪终端 / 管道 / 原生 su）+ 是否 ROOT + 启动参数。
 * 模式/ROOT 选择会持久化，下次打开脚本执行对话框时自动恢复上次的设置；
 * 启动参数按文件绝对路径分别保存（.so 等程序裸跑缺参数会认证失败，
 * 填过一次下次自动带上）。
 */
public final class ScriptExecOptions {

    /** 脚本的三种执行通道。 */
    public enum Mode {
        /** 伪终端：脚本跑在真 tty 上，isatty/颜色/交互都正常。 */
        PTY("pty"),
        /** 管道：普通 Process 管道，stdout/stderr 分流。 */
        PIPE("pipe"),
        /**
         * 原生 su：原生 .so 启动器（libmp_exec.so）+ su 全局命名空间直接
         * execve 目标，不经 shell 子进程；stdin/stdout/stderr 管道回传，
         * 输入按管道行缓冲规则。未勾 ROOT 时以应用 uid 直接跑启动器。
         */
        NATIVE_SU("native_su");

        public final String prefValue;

        Mode(String prefValue) {
            this.prefValue = prefValue;
        }

        public static Mode fromPref(String value) {
            // pipeso 已删除：旧版本保存的 pipeso 迁移为管道
            if ("pipeso".equals(value)) return PIPE;
            if (value != null) {
                for (Mode m : values()) {
                    if (m.prefValue.equals(value)) return m;
                }
            }
            return PTY;
        }
    }

    private static final String KEY_MODE = "script_exec_mode";
    private static final String KEY_USE_ROOT = "script_exec_use_root";
    private static final String KEY_ARGS_PREFIX = "script_exec_args_";

    public final Mode mode;
    public final boolean useRoot;
    /** 启动参数原文（shell 风格，如 {@code -k xxx --flag}），空串表示无参数。 */
    public final String arguments;

    public ScriptExecOptions(Mode mode, boolean useRoot) {
        this(mode, useRoot, "");
    }

    public ScriptExecOptions(Mode mode, boolean useRoot, String arguments) {
        this.mode = mode != null ? mode : Mode.PTY;
        this.useRoot = useRoot;
        this.arguments = arguments != null ? arguments.trim() : "";
    }

    /** 返回带上指定启动参数的副本（模式/ROOT 不变）。 */
    public ScriptExecOptions withArguments(String args) {
        return new ScriptExecOptions(mode, useRoot, args);
    }

    /** 读取上次保存的执行选项（没有保存过时：伪终端 + 非 ROOT + 无参数）。 */
    public static ScriptExecOptions load(Context context) {
        SharedPreferences prefs = PreferenceManager.getDefaultSharedPreferences(context);
        return new ScriptExecOptions(
                Mode.fromPref(prefs.getString(KEY_MODE, Mode.PTY.prefValue)),
                prefs.getBoolean(KEY_USE_ROOT, false));
    }

    /** 保存当前选择，下次恢复。 */
    public void save(Context context) {
        PreferenceManager.getDefaultSharedPreferences(context).edit()
                .putString(KEY_MODE, mode.prefValue)
                .putBoolean(KEY_USE_ROOT, useRoot)
                .apply();
    }

    /** 某文件上次保存的启动参数（没保存过返回空串）。 */
    public static String loadArguments(Context context, String absolutePath) {
        if (absolutePath == null) return "";
        return PreferenceManager.getDefaultSharedPreferences(context)
                .getString(argsKey(absolutePath), "");
    }

    /** 保存某文件的启动参数；清空时删掉记录，恢复裸跑。 */
    public static void saveArguments(Context context, String absolutePath, String args) {
        if (absolutePath == null) return;
        SharedPreferences.Editor editor =
                PreferenceManager.getDefaultSharedPreferences(context).edit();
        String value = args != null ? args.trim() : "";
        if (value.isEmpty()) editor.remove(argsKey(absolutePath));
        else editor.putString(argsKey(absolutePath), value);
        editor.apply();
    }

    /** 参数的偏好键：路径的 SHA-256，避免把完整路径塞进键名。 */
    static String argsKey(String absolutePath) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(absolutePath.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(KEY_ARGS_PREFIX);
            for (byte b : digest) sb.append(String.format("%02x", b));
            return sb.toString();
        } catch (Exception e) {
            return KEY_ARGS_PREFIX + Integer.toHexString(absolutePath.hashCode());
        }
    }
}
