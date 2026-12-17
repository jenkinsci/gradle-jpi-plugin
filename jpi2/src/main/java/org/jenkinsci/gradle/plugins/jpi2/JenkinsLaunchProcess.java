package org.jenkinsci.gradle.plugins.jpi2;

import java.io.BufferedReader;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

/** Owns a launch until its process tree and output reader have stopped. */
final class JenkinsLaunchProcess implements AutoCloseable {
    private static final Duration SHUTDOWN_TIMEOUT = Duration.ofSeconds(5);
    private static final Path PROC = System.getProperty("os.name").equals("Linux") ? Path.of("/proc") : null;
    private final Process process;
    private final Runnable cleanup;
    private final Duration shutdownTimeout;
    private InputStream input;
    private Thread reader;

    private JenkinsLaunchProcess(Process process, Runnable cleanup, Duration shutdownTimeout) {
        this.process = process;
        this.cleanup = cleanup;
        this.shutdownTimeout = shutdownTimeout;
    }

    static TestServerTask.LaunchResult run(Process process, Duration timeout, Consumer<String> output, Runnable cleanup)
            throws IOException, InterruptedException {
        return run(process, timeout, output, cleanup, SHUTDOWN_TIMEOUT);
    }

    static TestServerTask.LaunchResult run(
            Process process, Duration timeout, Consumer<String> output, Runnable cleanup, Duration shutdownTimeout)
            throws IOException, InterruptedException {
        TestServerTask.LaunchResult result;
        var deadline = System.nanoTime() + timeout.toNanos();
        try (var launch = new JenkinsLaunchProcess(process, cleanup, shutdownTimeout)) {
            if (process instanceof ContainedJenkinsProcess contained) contained.release();
            launch.input = process.getInputStream();
            var progress = new AtomicLong(System.nanoTime());
            var handlingLine = new AtomicBoolean();
            var verdict = new FutureTask<>(() -> launch.read(output, progress, handlingLine));
            launch.reader = new Thread(verdict, "jenkins-startup-output");
            launch.reader.setDaemon(true);
            launch.reader.start();
            // Waiting on a future makes cancellation interruptible even when readLine is blocked.
            try {
                result = awaitVerdict(process, verdict, deadline, progress, handlingLine);
                if (result.status() == TestServerTask.Status.EXITED
                        && process.isAlive()
                        && !process.waitFor(Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS)) {
                    result = new TestServerTask.LaunchResult(TestServerTask.Status.TIMEOUT, -1, null);
                }
            } catch (TimeoutException e) {
                result = new TestServerTask.LaunchResult(
                        process.isAlive() ? TestServerTask.Status.TIMEOUT : TestServerTask.Status.EXITED, -1, null);
            } catch (ExecutionException e) {
                var cause = e.getCause();
                if (cause instanceof IOException io) throw io;
                if (cause instanceof RuntimeException runtime) throw runtime;
                if (cause instanceof Error error) throw error;
                throw new IOException("Failed to read Jenkins output", cause);
            }
        }
        if (Thread.currentThread().isInterrupted() && result.status() != TestServerTask.Status.EXITED) {
            throw new InterruptedException("Jenkins launch interrupted during cleanup");
        }
        return switch (result.status()) {
            case TIMEOUT, EXITED ->
                new TestServerTask.LaunchResult(result.status(), process.exitValue(), result.detail());
            default -> result;
        };
    }

    private static TestServerTask.LaunchResult awaitVerdict(
            Process process,
            FutureTask<TestServerTask.LaunchResult> verdict,
            long deadline,
            AtomicLong progress,
            AtomicBoolean handlingLine)
            throws InterruptedException, ExecutionException, TimeoutException {
        while (true) {
            var remaining = deadline - System.nanoTime();
            if (remaining <= 0) throw new TimeoutException();
            try {
                return verdict.get(Math.min(remaining, TimeUnit.MILLISECONDS.toNanos(50)), TimeUnit.NANOSECONDS);
            } catch (TimeoutException idle) {
                // A slow logger must not discard a buffered verdict after launcher exit.
                // Only an idle pipe can indicate that an orphan is keeping stdout open.
                if (!process.isAlive()
                        && !handlingLine.get()
                        && System.nanoTime() - progress.get() >= TimeUnit.MILLISECONDS.toNanos(100))
                    return new TestServerTask.LaunchResult(TestServerTask.Status.EXITED, -1, null);
            }
        }
    }

    private TestServerTask.LaunchResult read(Consumer<String> output, AtomicLong progress, AtomicBoolean handlingLine)
            throws IOException {
        var lines = new BufferedReader(new InputStreamReader(input, StandardCharsets.UTF_8));
        String line;
        while ((line = lines.readLine()) != null) {
            handlingLine.set(true);
            try {
                output.accept(line);
                var verdict = TestServerTask.verdictForLine(line);
                if (verdict != null) return verdict;
            } finally {
                progress.set(System.nanoTime());
                handlingLine.set(false);
            }
        }
        return new TestServerTask.LaunchResult(TestServerTask.Status.EXITED, -1, null);
    }

    @Override
    public void close() throws IOException {
        // Resource closure preserves the first failure and suppresses later shutdown errors.
        try (var readerShutdown = (Closeable) this::stopReader;
                var output = input) {
            stopProcessTree();
        }
        // A failed shutdown must retain the work directory and must not permit another attempt.
        cleanup.run();
    }

    private void stopProcessTree() throws IOException {
        if (process instanceof JenkinsProcessContainment contained) {
            contained.stop(shutdownTimeout);
            return;
        }
        var children = new ArrayList<ProcessHandle>();
        try (var parentShutdown = (Closeable) this::stopParent) {
            var parentAlive = process.isAlive();
            process.descendants().forEach(children::add);
            var ownershipKnown = parentAlive && process.isAlive();
            children.forEach(ProcessHandle::destroyForcibly);
            // Once the launcher exits, reparented children disappear from descendants().
            // Retain the directory and prevent retries when ownership cannot be established.
            if (!ownershipKnown)
                throw new IOException("Jenkins launcher exited before its process tree could be captured (exit code "
                        + process.exitValue() + ")");
        }
        var interrupted = false;
        var deadline = System.nanoTime() + shutdownTimeout.toNanos();
        try {
            while (children.stream().anyMatch(child -> isRunning(child, PROC))) {
                var remaining = deadline - System.nanoTime();
                if (remaining <= 0) throw new IOException("Jenkins child processes did not terminate");
                try {
                    TimeUnit.NANOSECONDS.sleep(Math.min(remaining, TimeUnit.MILLISECONDS.toNanos(10)));
                } catch (InterruptedException e) {
                    interrupted = true;
                }
            }
        } finally {
            if (interrupted) Thread.currentThread().interrupt();
        }
    }

    static boolean isRunning(ProcessHandle child, Path proc) {
        if (!child.isAlive()) return false;
        if (proc == null) return true;
        try {
            // Linux may retain an exited orphan until PID 1 reaps it. Zombies hold no
            // work-directory files or ports, but ProcessHandle.onExit can wait forever.
            var stat = Files.readString(
                    proc.resolve(Long.toString(child.pid())).resolve("stat"), StandardCharsets.ISO_8859_1);
            var end = stat.lastIndexOf(')');
            if (end < 0 || stat.length() <= end + 2) return true;
            var state = stat.charAt(end + 2);
            return state != 'Z' && state != 'X';
        } catch (IOException | SecurityException e) {
            // An unavailable or unreadable proc entry must never justify premature cleanup.
            return child.isAlive();
        }
    }

    private void stopParent() throws IOException {
        process.destroy();
        if (!awaitProcess()) {
            process.destroyForcibly();
            if (!awaitProcess()) throw new IOException("Jenkins launch process did not terminate");
        }
    }

    private void stopReader() throws IOException {
        if (reader != null) {
            reader.interrupt();
            awaitReader();
        }
    }

    private boolean awaitProcess() {
        var interrupted = false;
        var deadline = System.nanoTime() + shutdownTimeout.toNanos();
        try {
            while (process.isAlive()) {
                var remaining = deadline - System.nanoTime();
                if (remaining <= 0) return false;
                try {
                    return process.waitFor(remaining, TimeUnit.NANOSECONDS);
                } catch (InterruptedException e) {
                    interrupted = true;
                }
            }
            return true;
        } finally {
            if (interrupted) Thread.currentThread().interrupt();
        }
    }

    private void awaitReader() throws IOException {
        var interrupted = false;
        var deadline = System.nanoTime() + shutdownTimeout.toNanos();
        try {
            while (reader.isAlive()) {
                var remaining = deadline - System.nanoTime();
                if (remaining <= 0) throw new IOException("Jenkins output reader did not stop");
                try {
                    TimeUnit.NANOSECONDS.timedJoin(reader, remaining);
                } catch (InterruptedException e) {
                    interrupted = true;
                }
            }
        } finally {
            if (interrupted) Thread.currentThread().interrupt();
        }
    }
}
