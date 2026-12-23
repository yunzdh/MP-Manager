package io.github.abdurazaaqmohammed.util.misc;

import android.content.Context;
import android.os.Build;
import android.os.Environment;

import java.io.File;
import java.io.FileWriter;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

import io.github.abdurazaaqmohammed.MPManager.BuildConfig;

/**
 * 测试版全套动作日志：写到 /storage/emulated/0/MP-test.log，
 * 方便真机复现后直接取文件找问题。
 *
 * <p>正式版（-PmpFormal=true 构建）BuildConfig.MP_TEST_LOG=false，
 * 本类全部方法直接返回，不写任何文件，R8 也会把调用点优化掉。
 *
 * <p>纪律：用户本人测试用，动作与内容全记（输入、输出、路径原文），
 * 控制字符转义成可见形式。正式版无此功能，日志文件只存在于测试机。
 * 无存储权限或写入失败时静默放弃，绝不影响正常功能。
 */
public final class MpTestLog {

    public static final boolean ENABLED = BuildConfig.MP_TEST_LOG;

    private static final long MAX_BYTES = 5L * 1024 * 1024;
    private static final Object WRITE_LOCK = new Object();
    private static volatile boolean initialized;

    private MpTestLog() {
    }

    /** App.onCreate 调用：装未捕获异常记录并写启动行。正式版空操作。 */
    public static void init(Context context) {
        if (!ENABLED || initialized) return;
        initialized = true;
        Thread.UncaughtExceptionHandler previous =
                Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler((thread, error) -> {
            log("crash", "uncaught in " + thread.getName() + "\n" + stack(error));
            // 给异步写盘留一点时间，崩溃日志才落得下去
            try {
                Thread.sleep(300);
            } catch (InterruptedException ignored) {
            }
            if (previous != null) previous.uncaughtException(thread, error);
        });
        log("app", "start version=" + BuildConfig.VERSION_NAME
                + " (" + BuildConfig.VERSION_CODE + ")"
                + " pkg=" + context.getPackageName()
                + " android=" + Build.VERSION.RELEASE
                + " sdk=" + Build.VERSION.SDK_INT
                + " device=" + Build.MANUFACTURER + " " + Build.MODEL);
    }

    public static void log(String tag, String msg) {
        if (!ENABLED) return;
        String line = timestamp() + " [" + Thread.currentThread().getName()
                + "] " + tag + ": " + msg + "\n";
        try {
            AppExecutors.io().execute(() -> write(line));
        } catch (Exception ignored) {
        }
    }

    /** 全文转义：换行、回车、制表与控制字符变成可见形式，其余原文保留。 */
    public static String escape(CharSequence s) {
        if (!ENABLED) return "";
        if (s == null) return "null";
        StringBuilder sb = new StringBuilder(s.length() + 16);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '\\' -> sb.append("\\\\");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                case 0x1B -> sb.append("\\e");
                default -> {
                    if (c < 0x20 || c == 0x7F) sb.append(String.format("\\x%02x", (int) c));
                    else sb.append(c);
                }
            }
        }
        return sb.toString();
    }

    /** 异常记类型与堆栈原文。 */
    public static String stack(Throwable e) {
        if (e == null) return "";
        StringWriter sw = new StringWriter();
        e.printStackTrace(new PrintWriter(sw));
        return sw.toString();
    }

    private static String timestamp() {
        return new SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US)
                .format(new Date());
    }

    private static void write(String line) {
        synchronized (WRITE_LOCK) {
        try {
            File dir = Environment.getExternalStorageDirectory();
            if (dir == null) return;
            File file = new File(dir, "MP-test.log");
            if (file.length() > MAX_BYTES) {
                File old = new File(dir, "MP-test.log.1");
                //noinspection ResultOfMethodCallIgnored
                old.delete();
                //noinspection ResultOfMethodCallIgnored
                file.renameTo(old);
            }
            try (FileWriter w = new FileWriter(file, true)) {
                w.write(line);
            }
        } catch (Exception ignored) {
            // 无存储权限等：静默放弃，日志功能绝不拖累主功能
        }
        }
    }
}
