package io.github.abdurazaaqmohammed.feature.files;

import android.content.Context;
import android.content.SharedPreferences;

import androidx.preference.PreferenceManager;

/**
 * 脚本执行选项：执行模式（伪终端 / 管道 / 原生 su）+ 是否 ROOT。
 * 模式/ROOT 选择会持久化，下次打开脚本执行对话框时自动恢复上次的设置。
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

    public final Mode mode;
    public final boolean useRoot;
    public ScriptExecOptions(Mode mode, boolean useRoot) {
        this.mode = mode != null ? mode : Mode.PTY;
        this.useRoot = useRoot;
    }

    /** 读取上次保存的执行选项（没有保存过时：伪终端 + 非 ROOT）。 */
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

}
