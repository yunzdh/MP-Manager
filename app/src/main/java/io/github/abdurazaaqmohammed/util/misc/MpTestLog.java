package io.github.abdurazaaqmohammed.util.misc;

import android.content.Context;
import android.content.SharedPreferences;
import android.preference.PreferenceManager;
import android.os.Build;
import android.os.Environment;
import android.util.Base64;

import java.io.BufferedWriter;
import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStreamWriter;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

import java.security.SecureRandom;

import io.github.abdurazaaqmohammed.MPManager.BuildConfig;

/**
 * 测试版全套动作日志：写到 /storage/emulated/0/Download/mpp/MP-test.log，
 * 方便真机复现后直接取文件找问题。
 *
 * <p>正式版默认关、测试版默认开，用户可在设置→其他→输出调试日志
 * 运行时开关；关闭时全部方法直接返回，不写任何文件。
 *
 * <p>纪律：用户本人测试用，动作与内容全记（输入、输出、路径原文），
 * 控制字符转义成可见形式。正式版无此功能，日志文件只存在于测试机。
 * 无存储权限或写入失败时静默放弃，绝不影响正常功能。
 *
 * <p>洪泛保护：专用单线程从 2000 条有界队列取日志，队列满时丢弃并计数，
 * 写线程每秒最多补一条丢弃计数。输出 chunk 转义后封顶 2KB，
 * 普通日志单行封顶 8KB，崩溃行封顶 64KB，截断时注明原始总字符数。
 * 每行 AES-256-GCM 加密后 Base64 落盘，防文件被捡到读明文。
 */
public final class MpTestLog {

    public static volatile boolean ENABLED = BuildConfig.MP_TEST_LOG;

    public static final String PREF_KEY = "mp_debug_log_enabled";

    private static final byte[] KEY_PART_A = {(byte) 185, (byte) 208, (byte) 169, 107, 36, 16, 78, 12, (byte) 218, (byte) 225, 86, (byte) 255, 117, (byte) 229, (byte) 227, (byte) 216, (byte) 231, 93, 95, 8, (byte) 182, 43, (byte) 174, 30, 127, 16, 25, 126, 48, 50, (byte) 223, (byte) 197};
    private static final byte[] KEY_PART_B = {(byte) 207, (byte) 190, 6, (byte) 169, (byte) 172, (byte) 162, (byte) 223, 6, 69, (byte) 128, 23, (byte) 187, 42, 32, (byte) 187, (byte) 221, (byte) 132, (byte) 151, 44, 127, (byte) 239, (byte) 201, (byte) 150, 51, 0, (byte) 207, (byte) 241, 66, 45, (byte) 156, (byte) 240, 37};
    private static final SecureRandom RANDOM = new SecureRandom();

    private static final long MAX_BYTES = 5L * 1024 * 1024;
    private static final int QUEUE_CAPACITY = 2000;
    private static final int MAX_CHUNK_BYTES = 2 * 1024;
    private static final int MAX_LINE_BYTES = 8 * 1024;
    private static final int MAX_CRASH_LINE_BYTES = 64 * 1024;
    private static final int BATCH_SIZE = 128;
    private static final long DROPPED_REPORT_INTERVAL_MS = 1000;
    private static final long OPEN_RETRY_INTERVAL_MS = 5000;
    private static final int MAX_ROTATION_FAILURES = 3;

    private static final ArrayBlockingQueue<String> QUEUE =
            new ArrayBlockingQueue<>(QUEUE_CAPACITY);
    private static final AtomicLong DROPPED = new AtomicLong();
    private static final Object START_LOCK = new Object();
    private static final Object FILE_LOCK = new Object();

    private static volatile boolean initialized;
    private static volatile boolean writerStarted;
    private static volatile boolean writerDisabled;

    // 以下状态只在 FILE_LOCK 内访问。writer 保持打开，轮转或出错时才关闭。
    private static BufferedWriter writer;
    private static long currentBytes;
    private static long nextOpenAttemptMillis;
    private static int rotationFailures;
    private static long lastDroppedReportMillis = System.currentTimeMillis();

    private MpTestLog() {
    }

    /** App.onCreate 调用：装未捕获异常记录并写启动行。正式版空操作。 */
    public static void init(Context context) {
        if (initialized) return;
        initialized = true;
        SharedPreferences prefs = PreferenceManager.getDefaultSharedPreferences(context);
        ENABLED = prefs.getBoolean(PREF_KEY, BuildConfig.MP_TEST_LOG);
        Thread.UncaughtExceptionHandler previous =
                Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler((thread, error) -> {
            if (ENABLED) {
                // 崩溃行不进队列，当前线程同步直写并 flush 后再链回原 handler。
                writeCrashDirect(capLine(formatLine("crash",
                        "uncaught in " + thread.getName() + "\n" + stack(error)),
                        MAX_CRASH_LINE_BYTES));
            }
            if (previous != null) previous.uncaughtException(thread, error);
        });
        if (!ENABLED) return;
        ensureWriterThread();
        log("app", "start version=" + BuildConfig.VERSION_NAME
                + " (" + BuildConfig.VERSION_CODE + ")"
                + " pkg=" + context.getPackageName()
                + " android=" + Build.VERSION.RELEASE
                + " sdk=" + Build.VERSION.SDK_INT
                + " device=" + Build.MANUFACTURER + " " + Build.MODEL
                + " logPath=" + logFilePath());
    }

    /** 设置开关切换：即时生效，不用重启。 */
    public static void setEnabled(Context context, boolean enabled) {
        PreferenceManager.getDefaultSharedPreferences(context)
                .edit().putBoolean(PREF_KEY, enabled).apply();
        ENABLED = enabled;
        if (enabled) {
            ensureWriterThread();
            log("app", "debug log enabled version=" + BuildConfig.VERSION_NAME
                    + " logPath=" + logFilePath());
        }
    }

    public static boolean isEnabled(Context context) {
        return PreferenceManager.getDefaultSharedPreferences(context)
                .getBoolean(PREF_KEY, BuildConfig.MP_TEST_LOG);
    }

    /** 删除日志文件及轮转文件。调用前应先关闭开关。 */
    public static void deleteLogFiles() {
        synchronized (FILE_LOCK) {
            closeWriterLocked();
            File base = Environment.getExternalStorageDirectory();
            if (base == null) return;
            File dir = new File(base, "Download/mpp");
            new File(dir, "MP-test.log").delete();
            new File(dir, "MP-test.log.1").delete();
        }
    }

    public static void log(String tag, String msg) {
        if (!ENABLED) return;
        if (writerDisabled) {
            DROPPED.incrementAndGet();
            return;
        }
        ensureWriterThread();
        if (!QUEUE.offer(capLine(formatLine(tag, msg), MAX_LINE_BYTES))) {
            DROPPED.incrementAndGet();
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

    /**
     * 输出 chunk 全文转义并封顶 2KB（按 UTF-8 字节计，含截断注记）。
     * 超限时只保留前部，并注明原始总字符数。
     */
    public static String escapeChunk(CharSequence s) {
        if (!ENABLED) return "";
        if (s == null) return "null";
        // 预留截断注记空间，保证注记加上正文仍不超过 2KB。
        int limit = MAX_CHUNK_BYTES - 48;
        StringBuilder sb = new StringBuilder(MAX_CHUNK_BYTES);
        int bytes = 0;
        boolean truncated = false;
        for (int i = 0; i < s.length();) {
            int cp = Character.codePointAt(s, i);
            String escaped = switch (cp) {
                case '\\' -> "\\\\";
                case '\n' -> "\\n";
                case '\r' -> "\\r";
                case '\t' -> "\\t";
                case 0x1B -> "\\e";
                default -> (cp < 0x20 || cp == 0x7F)
                        ? String.format("\\x%02x", cp) : null;
            };
            int tokenBytes = escaped != null ? escaped.length() : utf8Bytes(cp);
            if (bytes + tokenBytes > limit) {
                truncated = true;
                break;
            }
            if (escaped != null) sb.append(escaped);
            else sb.appendCodePoint(cp);
            bytes += tokenBytes;
            i += Character.charCount(cp);
        }
        if (truncated) {
            sb.append("...[truncated totalChars=").append(s.length()).append(']');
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

    private static int utf8Bytes(int cp) {
        if (cp < 0x80) return 1;
        if (cp < 0x800) return 2;
        if (cp < 0x10000) return 3;
        return 4;
    }

    private static String formatLine(String tag, String msg) {
        return timestamp() + " [" + Thread.currentThread().getName()
                + "] " + tag + ": " + msg + "\n";
    }

    /**
     * 单行封顶（按 UTF-8 字节计，含截断注记与行尾换行）。
     * 超大粘贴、文件操作路径列表等长行只保留前部，并注明原始总字符数；
     * 不拆代理对。未超限时原样返回。
     */
    private static String capLine(String line, int maxBytes) {
        // 快速路径：字符数不超过上限的四分之一时，UTF-8 字节数必然不超限。
        if (line.length() * 4 <= maxBytes) return line;
        // 预留截断注记与行尾换行空间。
        int limit = maxBytes - 48;
        int bytes = 0;
        int i = 0;
        while (i < line.length()) {
            int cp = Character.codePointAt(line, i);
            int tokenBytes = utf8Bytes(cp);
            if (bytes + tokenBytes > limit) break;
            bytes += tokenBytes;
            i += Character.charCount(cp);
        }
        if (i >= line.length()) return line;
        return line.substring(0, i)
                + "...[truncated totalChars=" + line.length() + "]\n";
    }

    private static String timestamp() {
        return new SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US)
                .format(new Date());
    }

    private static void ensureWriterThread() {
        if (writerStarted) return;
        synchronized (START_LOCK) {
            if (writerStarted) return;
            try {
                Thread thread = new Thread(MpTestLog::writerLoop, "MP-test-log");
                thread.setDaemon(true);
                thread.setPriority(Thread.MIN_PRIORITY);
                thread.start();
                writerStarted = true;
            } catch (Exception ignored) {
                // 线程起不来时 log() 仍只入有界队列，满后丢弃计数，不拖累主功能。
            }
        }
    }

    private static void writerLoop() {
        List<String> batch = new ArrayList<>(BATCH_SIZE);
        while (true) {
            try {
                String first = QUEUE.poll(1, TimeUnit.SECONDS);
                if (first != null) {
                    batch.add(first);
                    QUEUE.drainTo(batch, BATCH_SIZE - 1);
                    writeBatch(batch);
                    batch.clear();
                }
                reportDroppedIfDue();
            } catch (InterruptedException ignored) {
                // 写线程不响应中断退出，继续服务日志队列。
            } catch (Exception ignored) {
                batch.clear();
            }
        }
    }

    private static void writeBatch(List<String> batch) {
        synchronized (FILE_LOCK) {
            if (!ensureWriterLocked(false)) {
                DROPPED.addAndGet(batch.size());
                return;
            }
            int failed = 0;
            for (String line : batch) {
                if (!writeLineLocked(line)) failed++;
            }
            if (failed > 0) DROPPED.addAndGet(failed);
            flushLocked();
        }
    }

    private static void reportDroppedIfDue() {
        long now = System.currentTimeMillis();
        if (DROPPED.get() == 0
                || now - lastDroppedReportMillis < DROPPED_REPORT_INTERVAL_MS) {
            return;
        }
        synchronized (FILE_LOCK) {
            if (!ensureWriterLocked(false)) return;
            long dropped = DROPPED.getAndSet(0);
            if (dropped == 0) return;
            String line = timestamp() + " [MP-test-log] log: dropped="
                    + dropped + " queueCapacity=" + QUEUE_CAPACITY + "\n";
            if (writeLineLocked(line)) {
                flushLocked();
                lastDroppedReportMillis = now;
            } else {
                DROPPED.addAndGet(dropped);
            }
        }
    }

    private static void writeCrashDirect(String line) {
        synchronized (FILE_LOCK) {
            try {
                if (!ensureWriterLocked(true)) return;
                long dropped = DROPPED.getAndSet(0);
                if (dropped > 0) {
                    writeLineLocked(timestamp() + " [MP-test-log] log: dropped="
                            + dropped + " queueCapacity=" + QUEUE_CAPACITY + "\n");
                }
                writeLineLocked(line);
                writer.flush();
            } catch (Exception ignored) {
                // 崩溃路径只尽力落盘，绝不掩盖原始异常。
            }
        }
    }

    /** 调用方须持有 FILE_LOCK。line 已带换行。 */
    private static boolean writeLineLocked(String line) {
        try {
            if (currentBytes > MAX_BYTES && !rotateLocked()) return false;
            if (!ensureWriterLocked(false)) return false;
            String encrypted = encryptLine(line);
            if (encrypted == null) return false;
            writer.write(encrypted);
            currentBytes += encrypted.getBytes(StandardCharsets.UTF_8).length;
            return true;
        } catch (Exception ignored) {
            closeWriterLocked();
            nextOpenAttemptMillis =
                    System.currentTimeMillis() + OPEN_RETRY_INTERVAL_MS;
            return false;
        }
    }


    /** 每行独立加密：随机 nonce，输出 Base64(nonce+密文+tag) 一行。失败返回 null，不落明文。 */
    private static String encryptLine(String line) {
        try {
            String plain = line.endsWith("\n")
                    ? line.substring(0, line.length() - 1) : line;
            byte[] key = new byte[KEY_PART_A.length];
            for (int i = 0; i < key.length; i++) {
                key[i] = (byte) (KEY_PART_A[i] ^ KEY_PART_B[i]);
            }
            byte[] nonce = new byte[12];
            RANDOM.nextBytes(nonce);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"),
                    new GCMParameterSpec(128, nonce));
            byte[] body = cipher.doFinal(plain.getBytes(StandardCharsets.UTF_8));
            byte[] out = new byte[nonce.length + body.length];
            System.arraycopy(nonce, 0, out, 0, nonce.length);
            System.arraycopy(body, 0, out, nonce.length, body.length);
            return Base64.encodeToString(out, Base64.NO_WRAP) + "\n";
        } catch (Exception ignored) {
            return null;
        }
    }

    /** 调用方须持有 FILE_LOCK。writer 保持打开并以 UTF-8 追加。 */
    private static boolean ensureWriterLocked(boolean force) {
        if (writer != null) return true;
        if (writerDisabled && !force) return false;
        long now = System.currentTimeMillis();
        if (!force && now < nextOpenAttemptMillis) return false;
        try {
            File file = logFile();
            if (file == null) return false;
            writer = new BufferedWriter(new OutputStreamWriter(
                    new FileOutputStream(file, true), StandardCharsets.UTF_8));
            currentBytes = file.length();
            return true;
        } catch (Exception ignored) {
            writer = null;
            nextOpenAttemptMillis = now + OPEN_RETRY_INTERVAL_MS;
            return false;
        }
    }

    /**
     * 调用方须持有 FILE_LOCK。rename 失败时截断当前文件封顶，
     * 截断也连续失败 3 次则停写，避免文件无上限增长或反复重试。
     */
    private static boolean rotateLocked() {
        closeWriterLocked();
        try {
            File file = logFile();
            if (file == null) return false;
            File old = new File(file.getParentFile(), "MP-test.log.1");
            //noinspection ResultOfMethodCallIgnored
            old.delete();
            if (file.renameTo(old)) {
                rotationFailures = 0;
                currentBytes = 0;
                return ensureWriterLocked(false);
            }
            try (FileOutputStream truncate = new FileOutputStream(file, false)) {
                // rename 失败就清空当前文件，保证 5MB 上限仍然成立。
            }
            rotationFailures = 0;
            currentBytes = 0;
            return ensureWriterLocked(false);
        } catch (Exception ignored) {
            rotationFailures++;
            if (rotationFailures >= MAX_ROTATION_FAILURES) {
                writerDisabled = true;
            } else {
                nextOpenAttemptMillis =
                        System.currentTimeMillis() + OPEN_RETRY_INTERVAL_MS;
            }
            return false;
        }
    }

    /** 日志文件：外部存储 Download/mpp/MP-test.log。建目录失败返回 null。 */
    private static File logFile() {
        File base = Environment.getExternalStorageDirectory();
        if (base == null) return null;
        File dir = new File(base, "Download/mpp");
        if (!dir.isDirectory() && !dir.mkdirs() && !dir.isDirectory()) {
            return null;
        }
        return new File(dir, "MP-test.log");
    }

    private static String logFilePath() {
        File base = Environment.getExternalStorageDirectory();
        if (base == null) return "null";
        return new File(base, "Download/mpp/MP-test.log").getAbsolutePath();
    }

    private static void flushLocked() {
        try {
            if (writer != null) writer.flush();
        } catch (Exception ignored) {
            closeWriterLocked();
            nextOpenAttemptMillis =
                    System.currentTimeMillis() + OPEN_RETRY_INTERVAL_MS;
        }
    }

    private static void closeWriterLocked() {
        if (writer == null) return;
        try {
            writer.close();
        } catch (Exception ignored) {
        }
        writer = null;
    }
}
