package io.github.abdurazaaqmohammed.privilege.internal;

import io.github.abdurazaaqmohammed.privilege.api.ShellSession.ShellResult;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;

/**
 * Reusable interactive root shell session for fast metadata and listing queries.
 *
 * <p>Unlike one-shot {@code su -c} invocations, commands run over an open root
 * shell pipe, eliminating per-command {@code su} / {@code nsenter} process spawns
 * while remaining isolated from long-running transfer batches. Each command runs
 * inside a subshell framed by per-invocation stdout/stderr sentinels, and a
 * timeout watchdog destroys a wedged shell process so subsequent calls respawn
 * cleanly.
 */
final class PersistentRootShell {

    @FunctionalInterface
    interface ProcessLauncher {
        Process launch(boolean globalNs) throws IOException;
    }

    private static final int MAX_STDERR_CHARS = 32 * 1024;
    /** Hard cap on one command's stdout; beyond it the session is torn down. */
    private static final int MAX_STDOUT_CHARS = 8 * 1024 * 1024;
    /** How long a fresh session may take to prove uid 0 (su prompt included). */
    private static final int UID_HANDSHAKE_SECONDS = 20;
    private static final ScheduledExecutorService WATCHDOG =
            Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "root-shell-watchdog");
                t.setDaemon(true);
                return t;
            });

    private final ProcessLauncher launcher;
    /** Root-mode gate checked at execution entry. */
    private final BooleanSupplier gate;
    private final Object lock = new Object();
    /**
     * Short-held lock guarding session identity ({@link #process} +
     * {@link #sessionGeneration}) only. Adoption, spawn assignment, and
     * the teardown recheck+destroy run under it. A deferred teardown
     * therefore cannot kill a session from after Root came back on.
     * It stays separate from {@link #lock}. Teardown still force-kills
     * without waiting behind a running command.
     */
    private final Object sessionLock = new Object();
    private final AtomicLong seq = new AtomicLong();

    private volatile Process process;
    /** Bumped by reset/invalidate so a launch/queued exec from before fails. */
    private final AtomicLong resetGeneration = new AtomicLong();
    /** Generation that owns the live session; teardown kills only older sessions. */
    private volatile long sessionGeneration = -1L;
    private OutputStream stdin;
    private BufferedReader stdout;
    private boolean sessionGlobalNs;

    private volatile String activeErrToken;
    private volatile String activeErrStartToken;
    private volatile boolean activeErrStarted;
    private volatile StringBuilder activeErrBuf;
    private volatile CountDownLatch activeErrLatch;
    private volatile boolean errReset;

    PersistentRootShell(ProcessLauncher launcher) {
        this(launcher, () -> true);
    }

    PersistentRootShell(ProcessLauncher launcher, BooleanSupplier gate) {
        this.launcher = launcher;
        this.gate = gate;
    }

    /** Cheap synchronous invalidation: queued/startup execs fail from here on. */
    void invalidate() {
        resetGeneration.incrementAndGet();
    }

    private boolean stale(long gen) {
        return gen != resetGeneration.get() || !gate.getAsBoolean();
    }

    /**
     * Executes {@code command} in the persistent shell under {@code globalNs}.
     * On timeout, stream EOF, or I/O error the backing shell process is killed
     * so stale state cannot bleed into later commands.
     */
    ShellResult exec(String command, int timeoutSeconds, boolean globalNs) {
        if (command == null) return new ShellResult(-1, "", "Empty command");
        int timeout = Math.max(1, timeoutSeconds);
        long genAtEntry = resetGeneration.get();
        synchronized (lock) {
            if (stale(genAtEntry)) {
                return new ShellResult(-1, "", "Root shell reset");
            }
            try {
                ensureSessionLocked(globalNs, genAtEntry);
                final Process running = this.process;
                String id = seq.incrementAndGet() + "_" + UUID.randomUUID().toString().replace("-", "");
                String outToken = "__MP_OUT_" + id + "__:";
                String errToken = "__MP_ERR_" + id + "__";
                // Start sentinels: anything a previous command's background
                // children print after it finished arrives BEFORE these and
                // is discarded, instead of bleeding into this command.
                String outStartToken = "__MP_START_" + id + "__";
                String errStartToken = "__MP_ESTART_" + id + "__";

                StringBuilder errBuf = new StringBuilder();
                CountDownLatch errLatch = new CountDownLatch(1);
                activeErrBuf = errBuf;
                activeErrToken = errToken;
                activeErrStartToken = errStartToken;
                activeErrStarted = false;
                activeErrLatch = errLatch;
                errReset = false;

                AtomicBoolean done = new AtomicBoolean(false);
                ScheduledFuture<?> killFuture = WATCHDOG.schedule(() -> {
                    if (done.compareAndSet(false, true)) {
                        destroyProcess(running);
                    }
                }, timeout, TimeUnit.SECONDS);

                try {
                    if (stale(genAtEntry)) {
                        return new ShellResult(-1, "", "Root shell reset");
                    }
                    String script = "printf '%s\\n' '" + outStartToken + "'\n"
                            + "printf '%s\\n' '" + errStartToken + "' >&2\n"
                            + "(\n" + command + "\n)\n__mp_rc=$?\n"
                            + "printf '%s%d\\n' '" + outToken + "' $__mp_rc\n"
                            + "printf '%s\\n' '" + errToken + "' >&2\n";
                    stdin.write(script.getBytes(StandardCharsets.UTF_8));
                    stdin.flush();

                    StringBuilder out = new StringBuilder();
                    int exitCode = -1;
                    boolean gotSentinel = false;
                    boolean started = false;
                    boolean overflow = false;
                    String line;
                    while ((line = stdout.readLine()) != null) {
                        if (!started) {
                            // Discard stale/background output from before
                            // this command's start sentinel.
                            if (line.contains(outStartToken)) started = true;
                            continue;
                        }
                        int idx = line.indexOf(outToken);
                        if (idx >= 0) {
                            if (idx > 0) {
                                if (out.length() > 0) out.append('\n');
                                out.append(line, 0, idx);
                            }
                            exitCode = parseExitCode(line.substring(idx + outToken.length()));
                            gotSentinel = true;
                            break;
                        }
                        if (out.length() + line.length() > MAX_STDOUT_CHARS) {
                            overflow = true;
                            break;
                        }
                        if (out.length() > 0) out.append('\n');
                        out.append(line);
                    }

                    if (overflow) {
                        closeSessionLocked();
                        return new ShellResult(-1, "",
                                "Root shell output exceeded " + MAX_STDOUT_CHARS + " chars");
                    }
                    if (!gotSentinel) {
                        boolean timedOut = done.get();
                        closeSessionLocked();
                        String errText = safeErrText(errBuf);
                        if (timedOut) {
                            return new ShellResult(-1, out.toString(),
                                    errText.isEmpty() ? "Command timed out" : errText);
                        }
                        return new ShellResult(-1, out.toString(),
                                errText.isEmpty() ? "Root shell closed unexpectedly" : errText);
                    }

                    // Drain matching stderr sentinel so errors never leak into the next call.
                    boolean errDrained;
                    try {
                        errDrained = errLatch.await(1500, TimeUnit.MILLISECONDS);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        errDrained = false;
                    }
                    if (!errDrained) {
                        // stderr framing is desynced (a background child is
                        // holding the pipe): keep this result, but do not
                        // reuse the session for the next command.
                        closeSessionLocked();
                    }
                    String errText = safeErrText(errBuf);
                    if (done.get()) {
                        closeSessionLocked();
                        return new ShellResult(-1, out.toString(),
                                errText.isEmpty() ? "Command timed out" : errText);
                    }
                    return new ShellResult(exitCode, out.toString(), errText);
                } finally {
                    done.set(true);
                    killFuture.cancel(false);
                    activeErrToken = null;
                    activeErrStartToken = null;
                    activeErrStarted = false;
                    activeErrBuf = null;
                    activeErrLatch = null;
                }
            } catch (Exception e) {
                closeSessionLocked();
                return new ShellResult(-1, "", e.getMessage() == null ? "Shell execution failed" : e.getMessage());
            }
        }
    }

    /**
     * Terminates any active persistent shell so the next query spawns a
     * clean session. Force-kills the process FIRST, without the lock:
     * exec() holds the lock for the whole command, so waiting for it
     * (the old reset) blocked the caller — on the main thread, turning
     * Root off ANR'd for as long as the running command took. Killing
     * the process EOFs its pipes, the in-flight exec errors out and
     * releases the lock promptly. Identity guard: a session spawned
     * after this reset (Root toggled back on) is never touched.
     */
    void reset() {
        invalidate();
        teardownStale();
    }

    /**
     * Kills the live session only when it belongs to an older generation.
     * A session adopted or spawned after the invalidation (Root back on)
     * is left alone, so a deferred teardown cannot kill the new session.
     */
    void teardownStale() {
        // Recheck identity and generation and destroy under sessionLock,
        // the same lock adoption and spawn assignment use. A session
        // adopted or spawned after Root came back on stays untouched.
        // Claiming the session (process = null) also stops a later exec
        // from adopting the dying process. The kill itself does not wait
        // for the main lock, so a running command cannot block it.
        Process p;
        synchronized (sessionLock) {
            p = process;
            if (p != null && sessionGeneration < resetGeneration.get()) {
                process = null;
                destroyProcess(p);
            } else {
                p = null;
            }
        }
        synchronized (lock) {
            if (p != null && process == null) closeSessionLocked();
        }
        verifyDead(p);
    }

    /** Waits (bounded) for a force-killed process to actually die; re-kills once. */
    private static void verifyDead(Process p) {
        if (p == null) return;
        try {
            if (!NativeProcess.await(p, 2_000)) {
                destroyProcess(p);
                NativeProcess.await(p, 1_000);
            }
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        }
    }

    private void ensureSessionLocked(boolean globalNs, long gen) throws IOException {
        if (stale(gen)) throw new IOException("Root shell reset");
        synchronized (sessionLock) {
            if (process != null && NativeProcess.isAlive(process) && sessionGlobalNs == globalNs) {
                // Adopt the live session into this generation so a deferred
                // teardown from before Root came back on does not kill it.
                sessionGeneration = gen;
                return;
            }
        }
        closeSessionLocked();
        Process started = launcher.launch(globalNs);
        if (started == null) throw new IOException("Cannot launch root shell");
        if (stale(gen)) {
            // Reset (Root switched off) while su was launching: this
            // session must not survive behind the "off" UI.
            destroyProcess(started);
            verifyDead(started);
            throw new IOException("Root shell reset during launch");
        }
        synchronized (sessionLock) {
            this.process = started;
            this.sessionGeneration = gen;
            this.sessionGlobalNs = globalNs;
        }
        this.stdin = started.getOutputStream();
        this.stdout = new BufferedReader(new InputStreamReader(started.getInputStream(), StandardCharsets.UTF_8));
        startStderrDrain(started);
        // Keep shell environment predictable without inheriting non-C locale formatting,
        // and prove uid 0 before trusting the session: an su that silently
        // downgrades to a plain shell must not be treated as root.
        String uidToken = "__MP_UID_" + seq.incrementAndGet() + "__:";
        AtomicBoolean handshakeDone = new AtomicBoolean(false);
        ScheduledFuture<?> killFuture = WATCHDOG.schedule(() -> {
            if (handshakeDone.compareAndSet(false, true)) destroyProcess(started);
        }, UID_HANDSHAKE_SECONDS, TimeUnit.SECONDS);
        try {
            this.stdin.write(("export LC_ALL=C PS1='' PS2=''\n"
                    + "printf '%s%s\\n' '" + uidToken + "' \"$(id -u)\"\n")
                    .getBytes(StandardCharsets.UTF_8));
            this.stdin.flush();
            String line;
            boolean uidOk = false;
            while ((line = stdout.readLine()) != null) {
                int idx = line.indexOf(uidToken);
                if (idx >= 0) {
                    uidOk = "0".equals(line.substring(idx + uidToken.length()).trim());
                    break;
                }
            }
            if (!uidOk) {
                closeSessionLocked();
                throw new IOException("Root shell did not confirm uid 0");
            }
            if (stale(gen)) {
                // Reset (Root switched off) during the handshake: this
                // session must not survive behind the "off" UI.
                closeSessionLocked();
                throw new IOException("Root shell reset during launch");
            }
        } finally {
            handshakeDone.set(true);
            killFuture.cancel(false);
        }
    }

    private void startStderrDrain(final Process proc) {
        Thread errThread = new Thread(() -> {
            try (BufferedReader err = new BufferedReader(
                    new InputStreamReader(proc.getErrorStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = err.readLine()) != null) {
                    String token = activeErrToken;
                    String startToken = activeErrStartToken;
                    StringBuilder buf = activeErrBuf;
                    CountDownLatch latch = activeErrLatch;
                    if (startToken != null && line.contains(startToken)) {
                        activeErrStarted = true;
                        continue;
                    }
                    if (token != null && line.contains(token)) {
                        if (latch != null) latch.countDown();
                        continue;
                    }
                    // Only collect stderr between this command's start and
                    // end sentinels; background noise outside is dropped.
                    if (buf != null && !errReset && activeErrStarted) {
                        synchronized (buf) {
                            if (buf.length() < MAX_STDERR_CHARS) {
                                if (buf.length() > 0) buf.append('\n');
                                buf.append(line);
                            }
                        }
                    }
                }
            } catch (Exception ignored) {
            } finally {
                CountDownLatch latch = activeErrLatch;
                if (latch != null) latch.countDown();
            }
        }, "root-shell-stderr");
        errThread.setDaemon(true);
        errThread.start();
    }

    private void closeSessionLocked() {
        errReset = true;
        CountDownLatch latch = activeErrLatch;
        if (latch != null) latch.countDown();
        if (stdin != null) {
            try {
                stdin.write("exit\n".getBytes(StandardCharsets.UTF_8));
                stdin.flush();
            } catch (Exception ignored) {
            }
            try {
                stdin.close();
            } catch (Exception ignored) {
            }
            stdin = null;
        }
        if (stdout != null) {
            try {
                stdout.close();
            } catch (Exception ignored) {
            }
            stdout = null;
        }
        Process p;
        synchronized (sessionLock) {
            p = process;
            process = null;
        }
        if (p != null) destroyProcess(p);
    }

    private static void destroyProcess(Process p) {
        NativeProcess.destroy(p);
    }

    private static int parseExitCode(String suffix) {
        try {
            return Integer.parseInt(suffix.trim());
        } catch (Exception e) {
            return -1;
        }
    }

    private static String safeErrText(StringBuilder errBuf) {
        synchronized (errBuf) {
            return errBuf.toString();
        }
    }
}
