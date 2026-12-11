package org.jenkinsci.gradle.plugins.jpi2;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.sun.jna.Native;
import com.sun.jna.Platform;
import com.sun.jna.Pointer;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

@ResourceLock(Resources.SYSTEM_PROPERTIES)
class ContainedJenkinsProcessTest {
    @TempDir
    Path directory;

    @ParameterizedTest
    @ValueSource(strings = {"termination", "query"})
    void retainsWindowsHandleUntilASuccessfulRetry(String failure) throws Exception {
        var windows = mock(ContainedJenkinsProcess.Windows.class);
        var job = new Pointer(123);
        var delegate = mock(Process.class);
        when(windows.TerminateJobObject(job, 1)).thenReturn(!failure.equals("termination"), true);
        if (failure.equals("query")) {
            when(windows.QueryInformationJobObject(eq(job), eq(1), any(Pointer.class), eq(48), isNull()))
                    .thenReturn(false)
                    .thenAnswer(invocation -> {
                        invocation.<Pointer>getArgument(2).setInt(40, 0);
                        return true;
                    });
        } else {
            when(windows.QueryInformationJobObject(eq(job), eq(1), any(Pointer.class), eq(48), isNull()))
                    .thenAnswer(invocation -> {
                        invocation.<Pointer>getArgument(2).setInt(40, 0);
                        return true;
                    });
        }
        var process = new ContainedJenkinsProcess(delegate, job, windows);

        assertThatThrownBy(() -> process.stop(Duration.ofSeconds(1))).isInstanceOf(IOException.class);
        verify(windows, never()).CloseHandle(job);
        process.stop(Duration.ofSeconds(1));
        verify(windows).CloseHandle(job);
        clearInvocations(windows);
        process.stop(Duration.ofSeconds(1));
        verifyNoInteractions(windows);
    }

    @ParameterizedTest
    @ValueSource(strings = {"success", "crash", "exit", "fork"})
    void stopsEveryMemberIncludingForksAndOrphans(String mode) throws Exception {
        var pids = directory.resolve("pids");
        var command = command(mode, pids);
        var process = start(command);
        var cleaned = new AtomicBoolean();
        try {
            await().atMost(Duration.ofSeconds(15))
                    .until(() -> Files.exists(pids) && Files.readAllLines(pids).size() >= 2);
            if (mode.equals("exit"))
                assertThat(process.waitFor(15, TimeUnit.SECONDS)).isTrue();
            var result = JenkinsLaunchProcess.run(process, Duration.ofSeconds(1), ignored -> {}, () -> {
                assertStopped(pids);
                cleaned.set(true);
            });
            assertThat(result.status())
                    .isEqualTo(
                            switch (mode) {
                                case "success" -> TestServerTask.Status.SUCCESS;
                                case "crash" -> TestServerTask.Status.CRASH;
                                case "exit" -> TestServerTask.Status.EXITED;
                                default -> TestServerTask.Status.TIMEOUT;
                            });
            if (mode.equals("exit")) assertThat(result.exitCode()).isEqualTo(7);
            assertThat(cleaned).isTrue();
            assertStopped(pids);
        } finally {
            ((JenkinsProcessContainment) process).stop(Duration.ofSeconds(5));
        }
    }

    @Test
    void nativeContainmentSettingOverridesCommandLineJvmOptions() throws Exception {
        var command = command("native", directory.resolve("unused"));
        command.add(1, "-Dorg.gradle.native=true");
        var process = start(command);
        try {
            var result = JenkinsLaunchProcess.run(process, Duration.ofSeconds(15), ignored -> {}, () -> {});
            assertThat(result.status()).isEqualTo(TestServerTask.Status.SUCCESS);
        } finally {
            ((JenkinsProcessContainment) process).stop(Duration.ofSeconds(5));
        }
    }

    @Test
    void preservesQuotedArgumentsAcrossBothProcessBoundaries() throws Exception {
        var file = directory.resolve("arguments");
        var argument = "-Pvalue=spaces \"and quotes\" \\\\";
        var command = command("arguments", file);
        command.add(argument);
        var process = start(command);
        try {
            var result = JenkinsLaunchProcess.run(process, Duration.ofSeconds(15), ignored -> {}, () -> {});
            assertThat(result.status()).isEqualTo(TestServerTask.Status.SUCCESS);
            assertThat(Files.readString(file)).isEqualTo(argument);
        } finally {
            ((JenkinsProcessContainment) process).stop(Duration.ofSeconds(5));
        }
    }

    @Test
    void stillOwnsDescendantsAfterTheContainmentLauncherExits() throws Exception {
        var pids = directory.resolve("pids");
        var process = start(command("idle", pids));
        try {
            await().atMost(Duration.ofSeconds(15))
                    .until(() -> Files.exists(pids) && Files.readAllLines(pids).size() >= 2);
            process.destroyForcibly();
            assertThat(process.waitFor(15, TimeUnit.SECONDS)).isTrue();
            assertThat(Files.readAllLines(pids))
                    .anySatisfy(value -> assertThat(ProcessHandle.of(Long.parseLong(value))
                                    .map(ProcessHandle::isAlive)
                                    .orElse(false))
                            .isTrue());
            ((JenkinsProcessContainment) process).stop(Duration.ofSeconds(5));
            assertStopped(pids);
        } finally {
            ((JenkinsProcessContainment) process).stop(Duration.ofSeconds(5));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"jna.tmpdir", "jna.nounpack"})
    void forwardsNativeLoadingSettingsToTheHelper(String property) throws Exception {
        Native.getLastError();
        var file = Files.writeString(directory.resolve("not-a-directory"), "");
        var old = System.getProperty(property);
        var oldNoSys = System.setProperty("jna.nosys", "true");
        var oldBootPath = System.setProperty(
                "jna.boot.library.path", directory.resolve("missing").toString());
        System.setProperty(property, property.equals("jna.nounpack") ? "true" : file.toString());
        try {
            assertThatThrownBy(() -> {
                        var process = ContainedJenkinsProcess.start(
                                command("idle", directory.resolve("pids")), directory.toFile());
                        ((JenkinsProcessContainment) process).stop(Duration.ofSeconds(5));
                    })
                    .isInstanceOf(IOException.class)
                    .hasMessageContaining("containment");
        } finally {
            restore(property, old);
            restore("jna.nosys", oldNoSys);
            restore("jna.boot.library.path", oldBootPath);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"group", "signal", "list", "info"})
    void verifiesParentPosixBindingsBeforeTheHelperCanFork(String failure) throws Exception {
        var helper = new AtomicReference<Process>();
        var posix = mock(ContainedJenkinsProcess.Posix.class);
        var mac = mock(ContainedJenkinsProcess.Mac.class);
        assertThatThrownBy(() -> ContainedJenkinsProcess.start(
                        command("idle", directory.resolve("pids")), directory.toFile(), (process, name) -> {
                            helper.set(process);
                            var pid = Math.toIntExact(process.pid());
                            when(posix.getpgid(pid)).thenAnswer(invocation -> {
                                if (failure.equals("group")) throw new UnsatisfiedLinkError("getpgid");
                                return pid;
                            });
                            if (!failure.equals("group"))
                                when(posix.kill(-pid, 0)).thenAnswer(invocation -> {
                                    if (failure.equals("signal")) throw new UnsatisfiedLinkError("kill");
                                    return 0;
                                });
                            if (List.of("list", "info").contains(failure)) {
                                when(mac.proc_listpgrppids(pid, null, 0)).thenAnswer(invocation -> {
                                    if (failure.equals("list")) throw new UnsatisfiedLinkError("proc_listpgrppids");
                                    return 1;
                                });
                            }
                            if (failure.equals("info"))
                                when(mac.proc_pidinfo(eq(pid), eq(3), eq(0L), any(Pointer.class), eq(136)))
                                        .thenThrow(new UnsatisfiedLinkError("proc_pidinfo"));
                            ContainedJenkinsProcess.verifyPosix(process, posix, mac);
                            return null;
                        }))
                .isInstanceOf(IOException.class)
                .hasCauseInstanceOf(UnsatisfiedLinkError.class);
        await().atMost(Duration.ofSeconds(5)).until(() -> !helper.get().isAlive());
        assertThat(directory.resolve("pids")).doesNotExist();
    }

    @Test
    void destroysHandshakeHelperWhenTheParentCannotLoadNativeCode() throws Exception {
        var helper = new AtomicReference<Process>();
        assertThatThrownBy(() -> ContainedJenkinsProcess.start(
                        command("idle", directory.resolve("pids")), directory.toFile(), (process, name) -> {
                            helper.set(process);
                            throw new UnsatisfiedLinkError("parent native loader failed");
                        }))
                .isInstanceOf(IOException.class)
                .hasCauseInstanceOf(UnsatisfiedLinkError.class);
        assertThat(helper.get()).isNotNull();
        await().atMost(Duration.ofSeconds(5)).until(() -> !helper.get().isAlive());
    }

    @Test
    void forwardsTheJvmNativeLibrarySearchPath() throws Exception {
        Native.getLastError();
        var nativeName = Platform.isMac() ? "libjnidispatch.jnilib" : System.mapLibraryName("jnidispatch");
        var extracted = Native.extractFromResourcePath("/com/sun/jna/" + Platform.RESOURCE_PREFIX + "/" + nativeName);
        var nativeDirectory = Files.createDirectories(directory.resolve("native libraries"));
        Files.copy(extracted.toPath(), nativeDirectory.resolve(System.mapLibraryName("jnidispatch")));
        if (Platform.isMac()) {
            Files.copy(extracted.toPath(), nativeDirectory.resolve("libjnidispatch.jnilib"));
        }
        var oldPath = System.setProperty("java.library.path", nativeDirectory.toString());
        var oldNoUnpack = System.setProperty("jna.nounpack", "true");
        var oldNoSys = System.setProperty("jna.nosys", "false");
        var oldBootPath = System.setProperty(
                "jna.boot.library.path", directory.resolve("missing").toString());
        try {
            var process = start(command("idle", directory.resolve("pids")));
            ((JenkinsProcessContainment) process).stop(Duration.ofSeconds(5));
        } finally {
            restore("java.library.path", oldPath);
            restore("jna.nounpack", oldNoUnpack);
            restore("jna.nosys", oldNoSys);
            restore("jna.boot.library.path", oldBootPath);
        }
    }

    private static void restore(String property, String value) {
        if (value == null) System.clearProperty(property);
        else System.setProperty(property, value);
    }

    private Process start(List<String> command) throws Exception {
        var process = ContainedJenkinsProcess.start(command, directory.toFile());
        ((ContainedJenkinsProcess) process).release();
        return process;
    }

    private void assertStopped(Path pids) {
        try {
            for (var value : Files.readAllLines(pids)) {
                await().atMost(Duration.ofSeconds(15))
                        .untilAsserted(() -> assertThat(ProcessHandle.of(Long.parseLong(value))
                                        .map(handle -> JenkinsLaunchProcess.isRunning(
                                                handle,
                                                System.getProperty("os.name").equals("Linux")
                                                        ? Path.of("/proc")
                                                        : null))
                                        .orElse(false))
                                .isFalse());
            }
        } catch (Exception e) {
            throw new AssertionError(e);
        }
    }

    private static List<String> command(String mode, Path pids) throws Exception {
        return new ArrayList<>(List.of(
                Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-cp",
                Path.of(Probe.class
                                .getProtectionDomain()
                                .getCodeSource()
                                .getLocation()
                                .toURI())
                        .toString(),
                Probe.class.getName(),
                mode,
                pids.toString()));
    }

    public static class Probe {
        public static void main(String[] args) throws Exception {
            if (args[0].equals("native")) {
                if (!"false".equals(System.getProperty("org.gradle.native")))
                    throw new AssertionError("Native services remain enabled");
                System.out.println("Jenkins is fully up and running");
                Thread.sleep(60000);
                return;
            }
            if (args[0].equals("child")) {
                Thread.sleep(60000);
                return;
            }
            if (args[0].equals("arguments")) {
                Files.writeString(Path.of(args[1]), args[2]);
                System.out.println("Jenkins is fully up and running");
                Thread.sleep(60000);
                return;
            }
            var pids = Path.of(args[1]);
            var children = new ArrayList<Process>();
            var child = new ProcessBuilder(command("child", pids)).inheritIO().start();
            children.add(child);
            Files.write(pids, List.of(Long.toString(ProcessHandle.current().pid()), Long.toString(child.pid())));
            switch (args[0]) {
                case "success" -> System.out.println("Jenkins is fully up and running");
                case "crash" -> System.out.println("Failed Loading plugin");
                case "exit" -> System.exit(7);
                default -> {}
            }
            if (args[0].equals("fork")) {
                while (true) {
                    var fork = new ProcessBuilder(command("child", pids))
                            .inheritIO()
                            .start();
                    children.add(fork);
                    Files.writeString(pids, fork.pid() + "\n", StandardOpenOption.APPEND);
                    Thread.sleep(50);
                }
            }
            Thread.sleep(60000);
        }
    }
}
