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
        // shell shebang 走解释器读取，noexec 位置无 Root 也能跑
        assertTrue(cmd.contains("sh|bash|mksh|ash|dash|ksh|zsh)"));
        assertTrue(cmd.contains("exec \"$interp\" \"$RUN\""));
        assertTrue(cmd.contains("exec \"$interp\" \"$interp_arg\" \"$RUN\""));
        // CRLF shebang 先剥 \r，解释器参数不丢
        assertTrue(cmd.contains("tr -d '\\r'"));
        // 非 shell 解释器缺失明确报错，不回退 sh 误执行
        assertTrue(cmd.contains("解释器不可用: $interp"));
        assertTrue(cmd.contains("exit 127"));
        assertTrue(cmd.endsWith("else exec /system/bin/sh \"$RUN\"; fi"));
    }

    @Test
    public void directExecTargetClassification() throws Exception {
        assertTrue(ScriptExecEngine.isDirectExecTarget(
                tempFile(new byte[]{0x7F, 'E', 'L', 'F', 2})));
        assertTrue(ScriptExecEngine.isDirectExecTarget(
                tempFile("#!/usr/bin/python3\nprint(1)\n")));
        // shell 脚本由解释器读取，不算直跑目标，noexec 不拦
        assertTrue(!ScriptExecEngine.isDirectExecTarget(
                tempFile("#!/system/bin/sh\necho hi\n")));
        assertTrue(!ScriptExecEngine.isDirectExecTarget(
                tempFile("#!/usr/bin/env bash\necho hi\n")));
        assertTrue(!ScriptExecEngine.isDirectExecTarget(
                tempFile("echo hi\n")));
    }

    private static java.io.File tempFile(String content) throws Exception {
        return tempFile(content.getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    private static java.io.File tempFile(byte[] content) throws Exception {
        java.io.File file = java.io.File.createTempFile("mp-exec-test", ".sh");
        file.deleteOnExit();
        java.nio.file.Files.write(file.toPath(), content);
        return file;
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
        // TERM 后 SIGCONT 解冻（stop 先 SIGSTOP 冻结进程树）
        assertTrue(cmd.contains("kill -CONT"));
        // thaw() 定义在 TERM 之前，不能比 kill -CONT 位置；
        // 比 TERM 后 thaw 调用（thaw; sleep）的位置
        assertTrue(cmd.indexOf("thaw; sleep") > cmd.indexOf("kill -TERM"));
    }

    @Test
    public void killTreeCommandChecksStartTimeIdentity() {
        String cmd = ScriptExecEngine.killTreeCommand(
                4242, 987654L, 4242, "4242:987654,4300:987700");
        // 根身份核对在任何 kill 之前：pid 复用整棵不杀
        int gateAt = cmd.indexOf("then exit 0");
        int firstKillAt = cmd.indexOf("kill -TERM");
        assertTrue(gateAt >= 0 && firstKillAt > gateAt);
        assertTrue(cmd.contains("[ \"$(st_of 4242)\" != \"987654\" ]"));
        // 调用方冻结前记录的 pgid 与快照直接用，不再现场查 pgid
        assertTrue(cmd.contains("pgid=4242;"));
        assertTrue(cmd.contains("known=\"4242:987654 4300:987700\""));
        // 个体动手前逐个核 starttime，防 pid 复用误杀
        assertTrue(cmd.contains("same(){"));
        assertTrue(cmd.contains("if same \"$p\" \"$s\"; then kill -TERM"));
        assertTrue(cmd.contains("alive \"$p\" && same \"$p\" \"$s\""));
        // 组杀与最终 KILL 同样核根身份
        assertTrue(cmd.contains("same 4242 987654"));
        // 身份核对退出前先解冻快照进程，不晾在 SIGSTOP 状态
        assertTrue(cmd.contains("then thaw; exit 0; fi;"));
        // 解冻逐个核 starttime，身份未知不发 SIGCONT
        assertTrue(cmd.contains("thaw(){"));
        assertTrue(cmd.contains("[ \"$s\" != \"0\" ]"));
        assertTrue(cmd.contains("kill -CONT \"$p\""));
        // TERM 后调用 thaw 解冻，顺序在 TERM 之后
        assertTrue(cmd.indexOf("thaw; sleep") > cmd.indexOf("kill -TERM"));
        // same() 绝不放行空/0 starttime：身份未知不发信号，
        // 防 pid:0 与 pid:真实值并存时 pid 复用误杀
        assertTrue(cmd.contains("same(){ [ -n \"$2\" ] && [ \"$2\" != \"0\" ]"));
        assertTrue(!cmd.contains("[ -z \"$2\" ] || [ \"$2\" = \"0\" ]"));
        // known 按 pid 去重优先非零并丢弃身份未知项，
        // 首轮合并与每轮展开后都去重，known 不膨胀
        assertTrue(cmd.contains("dedupe(){"));
        assertTrue(cmd.contains("best[p]==\"0\""));
        assertTrue(cmd.indexOf("known=$(dedupe);")
                < cmd.indexOf("kill -TERM"));
        assertTrue(cmd.contains("known=\"$known $expanded\"; known=$(dedupe);"));
    }

    @Test
    public void mergeSnapshotEntryDedupesByPidPreferringNonzero() {
        java.util.List<String> snapshot = new java.util.ArrayList<>();
        assertTrue(ScriptExecEngine.mergeSnapshotEntry(snapshot, "4300:0"));
        // 同 pid 真实值替换 0，不共存
        assertTrue(ScriptExecEngine.mergeSnapshotEntry(snapshot, "4300:987700"));
        assertEquals(1, snapshot.size());
        assertEquals("4300:987700", snapshot.get(0));
        // 0 不覆盖真实值，重复真实值不重复添加
        assertTrue(!ScriptExecEngine.mergeSnapshotEntry(snapshot, "4300:0"));
        assertTrue(!ScriptExecEngine.mergeSnapshotEntry(snapshot, "4300:987700"));
        assertEquals(1, snapshot.size());
        assertEquals("4300:987700", snapshot.get(0));
        // 不同 pid 正常添加，坏格式拒绝
        assertTrue(ScriptExecEngine.mergeSnapshotEntry(snapshot, "4301:0"));
        assertEquals(2, snapshot.size());
        assertTrue(!ScriptExecEngine.mergeSnapshotEntry(snapshot, "bogus"));
    }

    @Test
    public void snapshotEntryAndIdentityChecks() {
        long[] parsed = ScriptExecEngine.parseSnapshotEntry("4300:987700");
        assertEquals(4300L, parsed[0]);
        assertEquals(987700L, parsed[1]);
        assertEquals(null, ScriptExecEngine.parseSnapshotEntry(null));
        assertEquals(null, ScriptExecEngine.parseSnapshotEntry("4300"));
        assertEquals(null, ScriptExecEngine.parseSnapshotEntry("x:1"));
        assertEquals(null, ScriptExecEngine.parseSnapshotEntry("0:1"));
        // 冻结和解冻都要求记录与当前 starttime 一致且非零
        assertTrue(ScriptExecEngine.identityVerified(987700L, 987700L));
        assertTrue(!ScriptExecEngine.identityVerified(987700L, 111L));
        assertTrue(!ScriptExecEngine.identityVerified(0L, 0L));
        assertTrue(!ScriptExecEngine.identityVerified(987700L, 0L));
    }

    @Test
    public void parseProcStatExtractsPgidAndStartTime() {
        // comm 含空格与括号：从最后一个 ')' 后切分
        String stat = "4242 (my (script) name) S 100 4242 4242 0 -1 4194304 "
                + "100 0 0 0 10 5 0 0 20 0 1 0 987654 1000000 100";
        long[] parsed = ScriptExecEngine.parseProcStat(stat);
        assertEquals(4242L, parsed[0]);
        assertEquals(987654L, parsed[1]);
        assertEquals(null, ScriptExecEngine.parseProcStat(null));
        assertEquals(null, ScriptExecEngine.parseProcStat("garbage"));
        assertEquals(null, ScriptExecEngine.parseProcStat("1 (x) S 0"));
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
