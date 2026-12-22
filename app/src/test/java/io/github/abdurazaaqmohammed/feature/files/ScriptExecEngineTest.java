package io.github.abdurazaaqmohammed.feature.files;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.Arrays;
import java.util.Collections;

/** 脚本执行引擎纯函数：命令组装、杀进程树、模式持久化解析。 */
public class ScriptExecEngineTest {

    @Test
    public void normalCommandInjectsPathAndCwd() {
        String cmd = ScriptExecEngine.buildShellCommand(
                "/data/adb/yuncc/clean.sh", "/data/adb/yuncc");
        assertTrue(cmd.contains("export PATH=/data/adb/ksu/bin:/data/adb/ap/bin"));
        assertTrue(cmd.contains("/data/adb/magisk"));
        assertTrue(cmd.contains("if cd /data/adb/yuncc"));
        // 切到脚本目录后以 ./文件名 形式执行，argv[0]/$0 为相对形式
        assertTrue(cmd.contains("then SCRIPT=clean.sh"));
        assertTrue(cmd.contains("RUN=\"./$SCRIPT\""));
        assertTrue(cmd.contains("printf '\\177ELF'"));
        assertTrue(cmd.contains("unset LD_PRELOAD"));
        assertTrue(cmd.endsWith("else exec /system/bin/sh \"$SCRIPT\"; fi"));
    }

    @Test
    public void pathsWithSpacesAreQuoted() {
        String cmd = ScriptExecEngine.buildShellCommand(
                "/sdcard/my script.sh", "/sdcard");
        assertTrue(cmd.contains("then SCRIPT='my script.sh'"));
        assertTrue(cmd.contains("else SCRIPT='/sdcard/my script.sh'"));
    }

    @Test
    public void argumentsAreForwardedToElfAndShell() {
        String cmd = ScriptExecEngine.buildShellCommand(
                "/data/adb/yuncc/enen/lib.so", "/data/adb/yuncc/enen",
                "-k secret --record-mirror");
        assertTrue(cmd.contains("set -- -k secret --record-mirror; "));
        assertTrue(cmd.contains("exec \"$RUN\" \"$@\"; "));
        assertTrue(cmd.endsWith("else exec /system/bin/sh \"$SCRIPT\" \"$@\"; fi"));
    }

    @Test
    public void emptyArgumentsKeepOriginalCommand() {
        assertEquals(
                ScriptExecEngine.buildShellCommand("/sdcard/a.sh", "/sdcard"),
                ScriptExecEngine.buildShellCommand("/sdcard/a.sh", "/sdcard", "  "));
    }

    @Test
    public void splitShellWordsHandlesQuotesAndEscapes() {
        assertEquals(Collections.emptyList(),
                ScriptExecEngine.splitShellWords(""));
        assertEquals(Collections.emptyList(),
                ScriptExecEngine.splitShellWords(null));
        assertEquals(Arrays.asList("-k", "a b", "--name=x y", "it's", ""),
                ScriptExecEngine.splitShellWords(
                        "-k 'a b' \"--name=x y\" it\\'s ''"));
        assertEquals(Arrays.asList("a\"b", "c$d", "e\\f"),
                ScriptExecEngine.splitShellWords("\"a\\\"b\" \"c\\$d\" e\\\\f"));
        // 未闭合引号宽容处理：剩余内容作参数
        assertEquals(Arrays.asList("-k", "abc"),
                ScriptExecEngine.splitShellWords("-k 'abc"));
    }

    @Test
    public void argumentWithQuoteIsSafelyQuotedInCommand() {
        String cmd = ScriptExecEngine.buildShellCommand(
                "/sdcard/a.sh", "/sdcard", "-k \"x; rm -rf /\"");
        // 分号只在被引用的参数内部，不会变成独立命令
        assertTrue(cmd.contains("set -- -k 'x; rm -rf /'; "));
    }

    @Test
    public void rootCommandUsesRootShellEnvironment() {
        String cmd = ScriptExecEngine.buildShellCommand(
                "/data/adb/yuncc/enen/lib.so", "/data/adb/yuncc/enen",
                "-k secret --record-mirror", true);
        assertTrue(cmd.contains("export HOME=/data/local/tmp"));
        assertTrue(cmd.contains("export TMPDIR=/data/local/tmp"));
        assertTrue(cmd.contains("export USER=root"));
        assertTrue(cmd.contains("then SCRIPT=lib.so"));
    }

    @Test
    public void killTreeCommandTargetsPidAndChildren() {
        String cmd = ScriptExecEngine.killTreeCommand(4242);
        assertTrue(cmd.contains("/proc/$p/task/$p/children"));
        assertTrue(cmd.contains("kill_tree 4242"));
        assertTrue(cmd.contains("kill -KILL -4242"));
    }

    @Test
    public void modePrefRoundTripAndDefault() {
        assertEquals(ScriptExecOptions.Mode.PTY,
                ScriptExecOptions.Mode.fromPref("pty"));
        // pipeso 已删除，旧保存值迁移为管道
        assertEquals(ScriptExecOptions.Mode.PIPE,
                ScriptExecOptions.Mode.fromPref("pipeso"));
        assertEquals(ScriptExecOptions.Mode.PIPE,
                ScriptExecOptions.Mode.fromPref("pipe"));
        assertEquals(ScriptExecOptions.Mode.NATIVE_SU,
                ScriptExecOptions.Mode.fromPref("native_su"));
        assertEquals(ScriptExecOptions.Mode.PTY,
                ScriptExecOptions.Mode.fromPref(null));
        assertEquals(ScriptExecOptions.Mode.PTY,
                ScriptExecOptions.Mode.fromPref("bogus"));
    }

    @Test
    public void nativeArgvForwardsArgsVerbatim() {
        assertEquals(
                java.util.Arrays.asList("/lib/libmp_exec.so", "--root", "--",
                        "/data/adb/x/run.so", "-k", "a b", "--record-mirror"),
                ScriptExecEngine.buildNativeArgv("/lib/libmp_exec.so",
                        "/data/adb/x/run.so",
                        java.util.Arrays.asList("-k", "a b", "--record-mirror"),
                        true));
        assertEquals(
                java.util.Arrays.asList("/lib/libmp_exec.so", "--", "/x/a.sh"),
                ScriptExecEngine.buildNativeArgv("/lib/libmp_exec.so",
                        "/x/a.sh", java.util.Collections.emptyList(), false));
    }

    @Test
    public void suArgvPrefersGlobalMountNamespaceWithFallbacks() {
        assertEquals(Arrays.asList("su", "--mount-master", "-c", "id"),
                ScriptExecEngine.buildSuArgv("su",
                        ScriptExecEngine.SuMode.MOUNT_MASTER, "id"));
        assertEquals(Arrays.asList("su", "-M", "-c", "id"),
                ScriptExecEngine.buildSuArgv("su",
                        ScriptExecEngine.SuMode.DASH_M, "id"));
        assertTrue(ScriptExecEngine.buildSuArgv("su",
                ScriptExecEngine.SuMode.NSENTER, "id").get(2)
                .contains("nsenter --mount=/proc/1/ns/mnt"));
        assertEquals(Arrays.asList("su", "-c", "id"),
                ScriptExecEngine.buildSuArgv("su",
                        ScriptExecEngine.SuMode.PLAIN, "id"));
    }
}
