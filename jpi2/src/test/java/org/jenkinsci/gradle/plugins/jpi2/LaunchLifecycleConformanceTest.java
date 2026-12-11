package org.jenkinsci.gradle.plugins.jpi2;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;
import org.gradle.api.GradleException;
import org.gradle.testfixtures.ProjectBuilder;
import org.jenkinsci.gradle.plugins.jpi2.formal.LaunchLifecycleState;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.mockito.Mockito;

@ResourceLock(Resources.SYSTEM_PROPERTIES)
class LaunchLifecycleConformanceTest {
    @TempDir
    Path directory;

    static Stream<LaunchLifecycleState> scenarios() {
        try (var states = LaunchLifecycleState.stream()) {
            var scenarios = states.filter(state -> state.phase().equals("done"))
                    .distinct()
                    .toList();
            assertThat(scenarios).hasSize(13);
            return scenarios.stream();
        }
    }

    @ParameterizedTest
    @MethodSource("scenarios")
    void matchesTlcLifecycleContract(LaunchLifecycleState scenario) throws Exception {
        var task = task();
        var marker = task.getSuccessMarker().get().getAsFile().toPath();
        Files.writeString(marker, "stale success");
        var processes = new ArrayList<ScriptedProcess>();
        var workDirectories = new ArrayList<Path>();
        var caller = Thread.currentThread();
        var oldTimeout = System.setProperty("testServer.timeoutSeconds", "1");
        var oldAttempts = System.setProperty("testServer.maxAttempts", "2");
        var oldPreserve = System.clearProperty(WorkDirectorySettings.PRESERVE_TEST_WORK_DIR_SYSTEM_PROPERTY);
        try (var launcher = Mockito.mockStatic(ContainedJenkinsProcess.class)) {
            launcher.when(() -> ContainedJenkinsProcess.start(Mockito.anyList(), Mockito.any()))
                    .thenAnswer(invocation -> {
                        assertThat(processes).allSatisfy(process -> {
                            assertThat(process.alive).isFalse();
                            assertThat(process.closed).isTrue();
                        });
                        assertThat(workDirectories)
                                .allSatisfy(path -> assertThat(path).doesNotExist());
                        assertThat(marker).doesNotExist();
                        var command = invocation.<List<String>>getArgument(0);
                        var workDirectory = command.stream()
                                .filter(arg -> arg.startsWith("-P" + WorkDirectorySettings.PROPERTY + "="))
                                .map(arg -> Path.of(arg.substring(arg.indexOf('=') + 1)))
                                .findFirst()
                                .orElseThrow();
                        assertThat(workDirectory).isDirectory();
                        var event = scenario.events().get(workDirectories.size());
                        workDirectories.add(workDirectory);
                        if (event.equals("launchError")) throw new IOException("injected launch failure");
                        var process = new ContainedScriptedProcess(event, caller);
                        processes.add(process);
                        return process;
                    });
            if (scenario.marker()) {
                task.runTestServer();
            } else {
                var failure = assertThatThrownBy(task::runTestServer).isInstanceOf(GradleException.class);
                var lastEvent = scenario.events().get(scenario.events().size() - 1);
                switch (lastEvent) {
                    case "interrupt" -> failure.hasCauseInstanceOf(InterruptedException.class);
                    case "exit" -> failure.hasMessageContaining("exit code 0");
                    case "readError", "launchError" -> failure.hasCauseInstanceOf(IOException.class);
                    case "crash" -> failure.hasMessageContaining("Jenkins failed to start");
                    case "timeout" -> failure.hasMessageContaining("after 2 attempts");
                    default -> throw new AssertionError(lastEvent);
                }
            }
            assertThat(Thread.currentThread().isInterrupted())
                    .isEqualTo(scenario.events().contains("interrupt"));
            assertThat(workDirectories).hasSize(scenario.attempt());
            assertThat(Files.exists(marker)).isEqualTo(scenario.marker());
            assertThat(processes).allSatisfy(process -> {
                assertThat(process.alive).isFalse();
                assertThat(process.closed).isTrue();
            });
            assertThat(workDirectories.subList(0, workDirectories.size() - 1))
                    .allSatisfy(path -> assertThat(path).doesNotExist());
            assertThat(Files.exists(workDirectories.get(workDirectories.size() - 1)))
                    .isEqualTo(scenario.directory());
        } finally {
            Thread.interrupted();
            restore("testServer.timeoutSeconds", oldTimeout);
            restore("testServer.maxAttempts", oldAttempts);
            restore(WorkDirectorySettings.PRESERVE_TEST_WORK_DIR_SYSTEM_PROPERTY, oldPreserve);
        }
    }

    @Test
    void retainsDirectoryWhenContainmentCannotBeEmptied() throws Exception {
        var process = Mockito.mock(ContainedScriptedProcess.class);
        Mockito.when(process.getInputStream())
                .thenReturn(
                        new ByteArrayInputStream("Jenkins is fully up and running\n".getBytes(StandardCharsets.UTF_8)));
        Mockito.doThrow(new IOException("containment did not empty"))
                .when((JenkinsProcessContainment) process)
                .stop(Mockito.any());
        var cleaned = new AtomicBoolean();
        assertThatThrownBy(() ->
                        JenkinsLaunchProcess.run(process, Duration.ofSeconds(1), line -> {}, () -> cleaned.set(true)))
                .isInstanceOf(IOException.class)
                .hasMessage("containment did not empty");
        assertThat(cleaned).isFalse();
    }

    @ParameterizedTest
    @CsvSource({"Jenkins is fully up and running,SUCCESS", "Failed Loading plugin,CRASH"})
    void drainsBufferedVerdictsWhileOutputLoggingMakesProgress(String verdict, TestServerTask.Status expected)
            throws Exception {
        var process = Mockito.mock(ContainedScriptedProcess.class);
        Mockito.when(process.getInputStream())
                .thenReturn(new ByteArrayInputStream(
                        ("first\nsecond\n" + verdict + "\n").getBytes(StandardCharsets.UTF_8)));
        var result = JenkinsLaunchProcess.run(
                process,
                Duration.ofSeconds(5),
                line -> {
                    try {
                        Thread.sleep(150);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                },
                () -> {});
        assertThat(result.status()).isEqualTo(expected);
    }

    @Test
    void preservesExitWhenAnOrphanHoldsStdoutOpen() throws Exception {
        var process = Mockito.mock(ContainedScriptedProcess.class);
        var closed = new CountDownLatch(1);
        Mockito.when(process.getInputStream()).thenReturn(new InputStream() {
            @Override
            public int read() throws IOException {
                try {
                    closed.await();
                    return -1;
                } catch (InterruptedException e) {
                    throw new IOException(e);
                }
            }

            @Override
            public void close() {
                closed.countDown();
            }
        });
        Mockito.when(process.exitValue()).thenReturn(7);
        var started = System.nanoTime();
        var result = JenkinsLaunchProcess.run(process, Duration.ofSeconds(5), line -> {}, () -> {});
        assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofSeconds(2));
        assertThat(result.status()).isEqualTo(TestServerTask.Status.EXITED);
        assertThat(result.exitCode()).isEqualTo(7);
    }

    @Test
    void preservesObservedExitDuringShutdownInterruption() throws Exception {
        var process = Mockito.mock(ContainedScriptedProcess.class);
        Mockito.when(process.getInputStream()).thenReturn(new ByteArrayInputStream(new byte[0]));
        Mockito.when(process.waitFor(Mockito.anyLong(), Mockito.any())).thenReturn(true);
        Mockito.when(process.exitValue()).thenReturn(7);
        Mockito.doAnswer(invocation -> {
                    Thread.currentThread().interrupt();
                    return null;
                })
                .when(process)
                .stop(Mockito.any());
        try {
            var result = JenkinsLaunchProcess.run(process, Duration.ofSeconds(1), line -> {}, () -> {});
            assertThat(result.status()).isEqualTo(TestServerTask.Status.EXITED);
            assertThat(result.exitCode()).isEqualTo(7);
            assertThat(Thread.currentThread().isInterrupted()).isTrue();
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    void removesUnusedWorkDirectoryWhenHandshakeIsInterrupted() throws Exception {
        var task = task();
        try (var launcher = Mockito.mockStatic(ContainedJenkinsProcess.class)) {
            launcher.when(() -> ContainedJenkinsProcess.start(Mockito.anyList(), Mockito.any()))
                    .thenThrow(new InterruptedException("handshake cancelled"));
            assertThatThrownBy(task::runTestServer).hasCauseInstanceOf(InterruptedException.class);
            try (var entries = Files.list(task.getTemporaryDir().toPath())) {
                assertThat(entries.toList()).isEmpty();
            }
            assertThat(Thread.currentThread().isInterrupted()).isTrue();
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    void escalatesWhenGracefulTerminationFails() throws Exception {
        var process = new ScriptedProcess("success", Thread.currentThread());
        process.gracefulTermination = false;
        var cleaned = new AtomicBoolean();
        JenkinsLaunchProcess.run(process, Duration.ofSeconds(1), line -> {}, () -> cleaned.set(true));
        assertThat(process.forced).isTrue();
        assertThat(process.alive).isFalse();
        assertThat(cleaned).isTrue();
    }

    @Test
    void retainsDirectoryWhenForcedTerminationFails() {
        var process = new ScriptedProcess("success", Thread.currentThread());
        process.gracefulTermination = false;
        process.forceTermination = false;
        var cleaned = new AtomicBoolean();
        assertThatThrownBy(() -> JenkinsLaunchProcess.run(
                        process, Duration.ofSeconds(1), line -> {}, () -> cleaned.set(true), Duration.ofMillis(20)))
                .isInstanceOf(IOException.class)
                .hasMessageContaining("did not terminate");
        assertThat(process.forced).isTrue();
        assertThat(process.closed).isTrue();
        assertThat(cleaned).isFalse();
    }

    @Test
    void preservesTerminationFailureWhenStreamClosureAlsoFails() {
        var process = new ScriptedProcess("success", Thread.currentThread());
        process.gracefulTermination = false;
        process.forceTermination = false;
        var closeFailure = new IOException("stream closure failed");
        process.closeFailure = closeFailure;
        var cleaned = new AtomicBoolean();

        assertThatThrownBy(() -> JenkinsLaunchProcess.run(
                        process, Duration.ofSeconds(1), line -> {}, () -> cleaned.set(true), Duration.ofMillis(20)))
                .isInstanceOf(IOException.class)
                .hasMessage("Jenkins launch process did not terminate")
                .hasSuppressedException(closeFailure);
        assertThat(process.closed).isTrue();
        assertThat(cleaned).isFalse();
    }

    @Test
    void preservesCaptureFailureWhenParentTerminationAlsoFails() {
        var process = new ScriptedProcess("success", Thread.currentThread());
        var captureFailure = new IllegalStateException("descendant capture failed");
        process.captureFailure = captureFailure;
        process.gracefulTermination = false;
        process.forceTermination = false;
        var cleaned = new AtomicBoolean();

        assertThatThrownBy(() -> JenkinsLaunchProcess.run(
                        process, Duration.ofSeconds(1), line -> {}, () -> cleaned.set(true), Duration.ofMillis(20)))
                .isSameAs(captureFailure)
                .satisfies(failure -> assertThat(failure.getSuppressed())
                        .extracting(Throwable::getMessage)
                        .containsExactly("Jenkins launch process did not terminate"));
        assertThat(cleaned).isFalse();
    }

    @Test
    void retainsDirectoryWhenOutputConsumerIgnoresInterruption() throws Exception {
        var process = new ScriptedProcess("success", Thread.currentThread());
        var release = new CountDownLatch(1);
        var reader = new AtomicReference<Thread>();
        var cleaned = new AtomicBoolean();
        var started = System.nanoTime();
        try {
            assertThatThrownBy(() -> JenkinsLaunchProcess.run(
                            process,
                            Duration.ofSeconds(1),
                            line -> {
                                reader.set(Thread.currentThread());
                                while (true) {
                                    try {
                                        release.await();
                                        return;
                                    } catch (InterruptedException ignored) {
                                        // Simulate a consumer that does not honor cancellation.
                                    }
                                }
                            },
                            () -> cleaned.set(true),
                            Duration.ofMillis(20)))
                    .isInstanceOf(IOException.class)
                    .hasMessage("Jenkins output reader did not stop");
            assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofSeconds(5));
            assertThat(reader.get().isAlive()).isTrue();
            assertThat(process.alive).isFalse();
            assertThat(cleaned).isFalse();
        } finally {
            release.countDown();
            if (reader.get() != null) {
                reader.get().join(5000);
                assertThat(reader.get().isAlive()).isFalse();
            }
        }
    }

    @Test
    void waitsForDescendantExitBeforeCleanup() throws Exception {
        var process = new ScriptedProcess("success", Thread.currentThread());
        var child = Mockito.mock(ProcessHandle.class);
        var exit = new CompletableFuture<ProcessHandle>();
        var stopping = new CountDownLatch(1);
        process.children = List.of(child);
        Mockito.when(child.destroyForcibly()).thenAnswer(invocation -> {
            stopping.countDown();
            return true;
        });
        Mockito.when(child.isAlive()).thenAnswer(ignored -> !exit.isDone());
        var cleaned = new AtomicBoolean();
        var finished = new CompletableFuture<TestServerTask.LaunchResult>();
        var caller = new Thread(() -> {
            try {
                finished.complete(
                        JenkinsLaunchProcess.run(process, Duration.ofSeconds(1), line -> {}, () -> cleaned.set(true)));
            } catch (Throwable e) {
                finished.completeExceptionally(e);
            }
        });
        caller.start();
        try {
            assertThat(stopping.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(cleaned).isFalse();
            assertThat(finished).isNotDone();
        } finally {
            exit.complete(child);
            caller.join(5000);
        }
        assertThat(finished.get(1, TimeUnit.SECONDS).status()).isEqualTo(TestServerTask.Status.SUCCESS);
        assertThat(cleaned).isTrue();
    }

    @Test
    void retainsDirectoryWhenDescendantDoesNotExit() {
        var process = new ScriptedProcess("success", Thread.currentThread());
        var child = Mockito.mock(ProcessHandle.class);
        process.children = List.of(child);
        Mockito.when(child.isAlive()).thenReturn(true);
        var cleaned = new AtomicBoolean();
        assertThatThrownBy(() -> JenkinsLaunchProcess.run(
                        process, Duration.ofSeconds(1), line -> {}, () -> cleaned.set(true), Duration.ofMillis(20)))
                .isInstanceOf(IOException.class)
                .hasMessageContaining("child processes did not terminate");
        assertThat(process.alive).isFalse();
        assertThat(process.closed).isTrue();
        assertThat(cleaned).isFalse();
    }

    @ParameterizedTest
    @CsvSource({"Z,false", "X,false", "R,true", "S,true", "D,true"})
    void distinguishesLinuxZombiesFromRunningDescendants(String state, boolean running) throws Exception {
        var proc = Files.createDirectories(directory.resolve("123"));
        Files.writeString(proc.resolve("stat"), "123 (worker (with) spaces)) " + state + " 1 2 3");
        var child = Mockito.mock(ProcessHandle.class);
        Mockito.when(child.isAlive()).thenReturn(true);
        Mockito.when(child.pid()).thenReturn(123L);

        assertThat(JenkinsLaunchProcess.isRunning(child, directory)).isEqualTo(running);
    }

    @Test
    void recognizesZombieWithNonUtf8ProcessName() throws Exception {
        var proc = Files.createDirectories(directory.resolve("123"));
        Files.write(proc.resolve("stat"), new byte[] {'1', '2', '3', ' ', '(', (byte) 0xff, ')', ' ', 'Z', ' ', '1'});
        var child = Mockito.mock(ProcessHandle.class);
        Mockito.when(child.isAlive()).thenReturn(true);
        Mockito.when(child.pid()).thenReturn(123L);

        assertThat(JenkinsLaunchProcess.isRunning(child, directory)).isFalse();
    }

    @Test
    void doesNotTreatUnreadableOrMalformedProcEntryAsExit() throws Exception {
        var child = Mockito.mock(ProcessHandle.class);
        Mockito.when(child.isAlive()).thenReturn(true);
        Mockito.when(child.pid()).thenReturn(123L);
        assertThat(JenkinsLaunchProcess.isRunning(child, directory)).isTrue();
        var proc = Files.createDirectories(directory.resolve("123"));
        Files.writeString(proc.resolve("stat"), "malformed");
        assertThat(JenkinsLaunchProcess.isRunning(child, directory)).isTrue();
        assertThat(JenkinsLaunchProcess.isRunning(child, null)).isTrue();
        Mockito.when(child.isAlive()).thenReturn(false);
        assertThat(JenkinsLaunchProcess.isRunning(child, directory)).isFalse();
    }

    @Test
    void launchFailureTakesPrecedenceOverCancellation() {
        var failure = new IOException("injected launch failure");
        var task = task();
        var caller = Thread.currentThread();
        try (var launcher = Mockito.mockStatic(ContainedJenkinsProcess.class)) {
            launcher.when(() -> ContainedJenkinsProcess.start(Mockito.anyList(), Mockito.any()))
                    .thenAnswer(invocation -> {
                        caller.interrupt();
                        throw failure;
                    });
            assertThatThrownBy(task::runTestServer)
                    .isInstanceOf(GradleException.class)
                    .satisfies(thrown -> assertThat(thrown.getCause()).isSameAs(failure));
            assertThat(caller.isInterrupted()).isTrue();
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    void stopsRealParentAndChildProcessesBeforeCleanup() throws Exception {
        var process = new ProcessBuilder(ProcessProbe.command())
                .redirectErrorStream(true)
                .start();
        var children = new ArrayList<ProcessHandle>();
        var cleaned = new AtomicBoolean();
        try {
            var result = JenkinsLaunchProcess.run(
                    process,
                    Duration.ofSeconds(15),
                    line -> {
                        if (line.startsWith("CHILD=")) {
                            children.add(ProcessHandle.of(Long.parseLong(line.substring(6)))
                                    .orElseThrow());
                        }
                    },
                    () -> {
                        assertThat(process.isAlive()).isFalse();
                        assertThat(children)
                                .hasSize(1)
                                .allSatisfy(child -> assertThat(JenkinsLaunchProcess.isRunning(
                                                child,
                                                System.getProperty("os.name").equals("Linux")
                                                        ? Path.of("/proc")
                                                        : null))
                                        .isFalse());
                        cleaned.set(true);
                    });
            assertThat(result.status()).isEqualTo(TestServerTask.Status.SUCCESS);
            assertThat(cleaned).isTrue();
        } finally {
            children.forEach(ProcessHandle::destroyForcibly);
            process.destroyForcibly();
        }
    }

    public static class ProcessProbe {
        static List<String> command() throws Exception {
            return List.of(
                    Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                    "-cp",
                    Path.of(ProcessProbe.class
                                    .getProtectionDomain()
                                    .getCodeSource()
                                    .getLocation()
                                    .toURI())
                            .toString(),
                    ProcessProbe.class.getName());
        }

        public static void main(String[] args) throws Exception {
            if (args.length == 0 || args[0].equals("orphan")) {
                var command = new ArrayList<>(command());
                command.add("child");
                var builder = new ProcessBuilder(command);
                if (args.length == 0) builder.inheritIO();
                else
                    builder.redirectOutput(ProcessBuilder.Redirect.DISCARD)
                            .redirectError(ProcessBuilder.Redirect.DISCARD);
                var child = builder.start();
                System.out.println("CHILD=" + child.pid());
                System.out.println("Jenkins is fully up and running");
                if (args.length > 0) return;
            }
            Thread.sleep(60000);
        }
    }

    @Test
    void retainsDirectoryWhenLauncherHasAlreadyOrphanedItsChild() throws Exception {
        var command = new ArrayList<>(ProcessProbe.command());
        command.add("orphan");
        var process = new ProcessBuilder(command).redirectErrorStream(true).start();
        ProcessHandle child = null;
        var cleaned = new AtomicBoolean();
        try {
            var line = process.inputReader().readLine();
            assertThat(line).startsWith("CHILD=");
            child = ProcessHandle.of(Long.parseLong(line.substring(6))).orElseThrow();
            assertThat(process.waitFor(15, TimeUnit.SECONDS)).isTrue();
            assertThat(child.isAlive()).isTrue();
            assertThatThrownBy(() -> JenkinsLaunchProcess.run(
                            process, Duration.ofSeconds(1), output -> {}, () -> cleaned.set(true)))
                    .isInstanceOf(IOException.class)
                    .hasMessageContaining("exited before its process tree could be captured");
            assertThat(cleaned).isFalse();
        } finally {
            if (child != null) child.destroyForcibly();
            process.destroyForcibly();
        }
    }

    @Test
    void cleansUpAfterOutputConsumerFailure() {
        var process = new ScriptedProcess("success", Thread.currentThread());
        var cleaned = new AtomicBoolean();
        assertThatThrownBy(() -> JenkinsLaunchProcess.run(
                        process,
                        Duration.ofSeconds(1),
                        line -> {
                            throw new IllegalStateException("consumer failure");
                        },
                        () -> cleaned.set(true)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("consumer failure");
        assertThat(process.alive).isFalse();
        assertThat(cleaned).isTrue();
    }

    @Test
    void propagatesCleanupFailureAfterStoppingProcess() {
        var process = new ScriptedProcess("success", Thread.currentThread());
        assertThatThrownBy(() -> JenkinsLaunchProcess.run(process, Duration.ofSeconds(1), line -> {}, () -> {
                    assertThat(process.alive).isFalse();
                    assertThat(process.closed).isTrue();
                    throw new IllegalStateException("cleanup failure");
                }))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("cleanup failure");
    }

    private static void restore(String property, String value) {
        if (value == null) System.clearProperty(property);
        else System.setProperty(property, value);
    }

    private TestServerTask task() {
        var project =
                ProjectBuilder.builder().withProjectDir(directory.toFile()).build();
        var task = project.getTasks().create("testLaunch", TestServerTask.class);
        task.getRootDir().set(directory.toString());
        task.getGradleExecutable().set("unused");
        task.getJavaHome().set(System.getProperty("java.home"));
        task.getInitScriptPaths().set(List.of());
        task.getIncludedBuilds().set(List.of());
        task.getGradleUserHome().set(directory.toString());
        task.getOffline().set(false);
        task.getBuildCacheEnabled().set(false);
        task.getRefreshDependencies().set(false);
        task.getContinueOnFailure().set(false);
        task.getParallelExecution().set(false);
        task.getProfile().set(false);
        task.getDryRun().set(false);
        task.getSystemProperties().set(Map.of());
        task.getProjectProperties().set(Map.of());
        task.getServerTaskPath().set(":server");
        task.getSuccessMarker().set(directory.resolve("success").toFile());
        return task;
    }

    private static final class ContainedScriptedProcess extends ScriptedProcess implements JenkinsProcessContainment {
        ContainedScriptedProcess(String event, Thread caller) {
            super(event, caller);
        }

        @Override
        public void stop(Duration timeout) throws IOException {
            destroyForcibly();
        }
    }

    private static class ScriptedProcess extends Process {
        private final AtomicBoolean alive = new AtomicBoolean(true);
        private final AtomicBoolean closed = new AtomicBoolean();
        private final AtomicBoolean forced = new AtomicBoolean();
        private final CountDownLatch stopped = new CountDownLatch(1);
        private final InputStream input;
        private IOException closeFailure;
        private RuntimeException captureFailure;
        private boolean gracefulTermination = true;
        private boolean forceTermination = true;
        private List<ProcessHandle> children = List.of();

        ScriptedProcess(String event, Thread caller) {
            var text = switch (event) {
                case "success" -> "Jenkins is fully up and running\n";
                case "crash" -> "Failed Loading plugin\n";
                default -> "";
            };
            var bytes = new ByteArrayInputStream(text.getBytes(StandardCharsets.UTF_8));
            input = new InputStream() {
                @Override
                public int read() throws IOException {
                    if (event.equals("readError")) throw new IOException("injected read failure");
                    if (event.equals("exit")) stop();
                    if (event.equals("interrupt")) caller.interrupt();
                    if (event.equals("timeout") || event.equals("interrupt")) {
                        try {
                            if (!stopped.await(10, TimeUnit.SECONDS)) throw new IOException("process never stopped");
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                            throw new IOException(e);
                        }
                        return -1;
                    }
                    return bytes.read();
                }

                @Override
                public void close() throws IOException {
                    closed.set(true);
                    stopped.countDown();
                    if (closeFailure != null) throw closeFailure;
                }
            };
        }

        @Override
        public InputStream getInputStream() {
            return input;
        }

        @Override
        public OutputStream getOutputStream() {
            return OutputStream.nullOutputStream();
        }

        @Override
        public InputStream getErrorStream() {
            return InputStream.nullInputStream();
        }

        @Override
        public int waitFor() {
            throw new AssertionError("Unbounded waitFor must not be used");
        }

        @Override
        public boolean waitFor(long timeout, TimeUnit unit) {
            return !alive.get();
        }

        @Override
        public int exitValue() {
            if (alive.get()) throw new IllegalThreadStateException();
            return 0;
        }

        @Override
        public boolean isAlive() {
            return alive.get();
        }

        @Override
        public Stream<ProcessHandle> descendants() {
            if (captureFailure != null) throw captureFailure;
            return children.stream();
        }

        @Override
        public void destroy() {
            if (gracefulTermination) stop();
        }

        @Override
        public Process destroyForcibly() {
            forced.set(true);
            if (forceTermination) stop();
            return this;
        }

        private void stop() {
            alive.set(false);
            stopped.countDown();
        }
    }
}
