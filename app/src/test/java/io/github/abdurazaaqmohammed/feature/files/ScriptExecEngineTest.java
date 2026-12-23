package io.github.abdurazaaqmohammed.feature.files;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.Arrays;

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
    public void rootCommandUsesRootShellEnvironment() {
        String cmd = ScriptExecEngine.buildShellCommand(
                "/data/adb/yuncc/enen/lib.so", "/data/adb/yuncc/enen", true);
        assertTrue(cmd.contains("export HOME=/data/local/tmp"));
        assertTrue(cmd.contains("export TMPDIR=/data/local/tmp"));
        assertTrue(cmd.contains("export USER=root"));
        assertTrue(cmd.contains("then SCRIPT=lib.so"));
    }

    @Test
    public void killTreeCommandTargetsPidAndChildren() {
        String cmd = ScriptExecEngine.killTreeCommand(4242);
        assertTrue(cmd.contains("/proc/$p/task/$p/children"));
        assertTrue(cmd.contains("collect 4242"));
        // 组杀前核实 pgid == pid，不无条件杀进程组
        assertTrue(cmd.contains("ps -o pgid= -p 4242"));
        assertTrue(cmd.contains("[ \"$pgid\" = \"4242\" ]"));
        assertTrue(cmd.contains("kill -KILL -4242"));
        // pgid 必须在杀任何进程之前记录：根进程死后查不到 pgid，
        // 组杀会永远不执行（旧版 bug）
        int pgidAt = cmd.indexOf("pgid=$(ps");
        int firstKillAt = cmd.indexOf("kill -TERM");
        assertTrue(pgidAt >= 0 && firstKillAt > pgidAt);
        // TERM 先组杀再个体杀，覆盖已 reparent 的同组后代与 setsid 后代
        assertTrue(cmd.contains("kill -TERM -4242"));
        // 多轮重快照 + 残留复查（僵尸视为已死）
        assertTrue(cmd.contains("while [ $round -lt 4 ]"));
        assertTrue(cmd.contains("survivors"));
        assertTrue(cmd.contains("[ \"$st\" != \"Z\" ]"));
    }

    @Test
    public void modePrefRoundTripAndDefault() {
        assertEquals(ScriptExecOptions.Mode.PTY,
                ScriptExecOptions.Mode.fromPref("pty"));
        // pipeso 已删除，旧保存值迁移为管道
        assertEquals(ScriptExecOptions.Mode.NATIVE_SU,
                ScriptExecOptions.Mode.fromPref("pipeso"));
        assertEquals(ScriptExecOptions.Mode.NATIVE_SU,
                ScriptExecOptions.Mode.fromPref("pipe"));
        assertEquals(ScriptExecOptions.Mode.NATIVE_SU,
                ScriptExecOptions.Mode.fromPref("native_su"));
        assertEquals(ScriptExecOptions.Mode.PTY,
                ScriptExecOptions.Mode.fromPref(null));
        assertEquals(ScriptExecOptions.Mode.PTY,
                ScriptExecOptions.Mode.fromPref("bogus"));
    }

    @Test
    public void nativeArgvShape() {
        assertEquals(
                java.util.Arrays.asList("/lib/libmp_exec.so", "--root", "--",
                        "/data/adb/x/run.so"),
                ScriptExecEngine.buildNativeArgv("/lib/libmp_exec.so",
                        "/data/adb/x/run.so", true));
        assertEquals(
                java.util.Arrays.asList("/lib/libmp_exec.so", "--", "/x/a.sh"),
                ScriptExecEngine.buildNativeArgv("/lib/libmp_exec.so",
                        "/x/a.sh", false));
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
