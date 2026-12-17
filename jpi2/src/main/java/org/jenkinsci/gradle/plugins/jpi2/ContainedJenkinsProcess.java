package org.jenkinsci.gradle.plugins.jpi2;

import com.sun.jna.LastErrorException;
import com.sun.jna.Library;
import com.sun.jna.Memory;
import com.sun.jna.Native;
import com.sun.jna.Platform;
import com.sun.jna.Pointer;
import com.sun.jna.WString;
import com.sun.jna.win32.StdCallLibrary;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.function.IntUnaryOperator;

/** Establishes ownership before allowing the nested build to fork. */
final class ContainedJenkinsProcess extends Process implements JenkinsProcessContainment {
    private final Process delegate;
    private final Pointer job;
    private final Windows windows;
    private boolean stopped;
    private boolean released;

    private ContainedJenkinsProcess(Process delegate, Pointer job) {
        this(delegate, job, job == null ? null : WindowsApi.INSTANCE);
    }

    ContainedJenkinsProcess(Process delegate, Pointer job, Windows windows) {
        this.windows = windows;
        this.delegate = delegate;
        this.job = job;
    }

    static Process start(List<String> command, File directory) throws IOException, InterruptedException {
        return start(command, directory, (process, name) -> {
            if (!Platform.isWindows()) {
                verifyPosix(process, Posix.INSTANCE, Platform.isMac() ? Mac.INSTANCE : null);
                return null;
            }
            var job = WindowsApi.INSTANCE.OpenJobObjectW(0x001f003f, false, new WString(name));
            if (job == null) throw nativeFailure("OpenJobObject");
            return job;
        });
    }

    static void verifyPosix(Process helper, Posix posix, Mac mac) throws IOException {
        var pid = Math.toIntExact(helper.pid());
        if (posix.getpgid(pid) != pid) throw new IOException("Jenkins helper does not own its process group");
        posix.kill(-pid, 0);
        // Resolve every parent-side native function before releasing the helper to fork.
        if (mac != null) {
            if (mac.proc_listpgrppids(pid, null, 0) <= 0) throw nativeFailure("list process group");
            try (var info = new Memory(136)) {
                if (mac.proc_pidinfo(pid, 3, 0, info, 136) != 136) throw nativeFailure("read process group member");
            }
        }
    }

    @FunctionalInterface
    interface JobOpener {
        Pointer open(Process process, String name) throws IOException;
    }

    static Process start(List<String> command, File directory, JobOpener opener)
            throws IOException, InterruptedException {
        var name = "jpi-test-" + UUID.randomUUID();
        var arguments = new ArrayList<>(List.of(
                Path.of(System.getProperty("java.home"), "bin", Platform.isWindows() ? "java.exe" : "java")
                        .toString(),
                "--enable-native-access=ALL-UNNAMED"));
        System.getProperties().stringPropertyNames().stream()
                .filter(key ->
                        key.startsWith("jna.") || key.equals("java.io.tmpdir") || key.equals("java.library.path"))
                .sorted()
                .map(key -> "-D" + key + "=" + System.getProperty(key))
                .forEach(arguments::add);
        arguments.addAll(List.of(
                "-cp",
                location(ContainedJenkinsProcess.class) + File.pathSeparator + location(Native.class),
                Launcher.class.getName(),
                name));
        arguments.addAll(command);
        var process = new ProcessBuilder(WindowsGradleLauncher.processArguments(arguments))
                .directory(directory)
                .redirectErrorStream(true)
                .start();
        Pointer job = null;
        try {
            var ready = new FutureTask<>(() -> {
                var output = process.inputReader(StandardCharsets.UTF_8);
                var diagnostic = new StringBuilder();
                String line;
                while ((line = output.readLine()) != null) {
                    if (line.equals(name)) return line;
                    diagnostic.append(line).append('\n');
                    if (diagnostic.length() > 16384) break;
                }
                return diagnostic.toString();
            });
            var reader = new Thread(ready, "jenkins-containment-handshake");
            reader.setDaemon(true);
            reader.start();
            var message = ready.get(30, TimeUnit.SECONDS);
            if (!name.equals(message))
                throw new IOException("Could not establish Jenkins process containment: " + message);
            job = opener.open(process, name);
            return new ContainedJenkinsProcess(process, job);
        } catch (InterruptedException e) {
            process.destroyForcibly();
            if (job != null) WindowsApi.INSTANCE.CloseHandle(job);
            throw e;
        } catch (Exception | LinkageError e) {
            // The launcher cannot spawn the build until the handshake succeeds.
            process.destroyForcibly();
            if (job != null) WindowsApi.INSTANCE.CloseHandle(job);
            if (e instanceof IOException io) throw io;
            throw new IOException("Could not establish Jenkins process containment", e);
        }
    }

    void release() throws IOException {
        if (released) return;
        // The lifecycle owner must be installed before a pipe failure can leave a running build.
        delegate.getOutputStream().write('\n');
        delegate.getOutputStream().flush();
        released = true;
    }

    private static String location(Class<?> type) throws IOException {
        try {
            return Path.of(type.getProtectionDomain()
                            .getCodeSource()
                            .getLocation()
                            .toURI())
                    .toString();
        } catch (Exception e) {
            throw new IOException("Cannot locate Jenkins containment launcher", e);
        }
    }

    @Override
    public void stop(Duration timeout) throws IOException {
        if (stopped) return;
        var interrupted = false;
        var deadline = System.nanoTime() + timeout.toNanos();
        try {
            if (job != null) {
                if (!windows.TerminateJobObject(job, 1)) throw nativeFailure("TerminateJobObject");
            } else {
                // Group termination covers forks after enumeration and children reparented on exit.
                signalGroup(9);
            }
            while (hasMembers()) {
                if (System.nanoTime() >= deadline) throw new IOException("Jenkins process containment did not empty");
                try {
                    TimeUnit.MILLISECONDS.sleep(10);
                } catch (InterruptedException e) {
                    interrupted = true;
                }
            }
            while (delegate.isAlive()) {
                var remaining = deadline - System.nanoTime();
                if (remaining <= 0) throw new IOException("Jenkins containment launcher did not terminate");
                try {
                    delegate.waitFor(remaining, TimeUnit.NANOSECONDS);
                } catch (InterruptedException e) {
                    interrupted = true;
                }
            }
            stopped = true;
            if (job != null) windows.CloseHandle(job);
        } finally {
            if (interrupted) Thread.currentThread().interrupt();
        }
    }

    private boolean hasMembers() throws IOException {
        if (job != null) {
            try (var accounting = new Memory(48)) {
                if (!windows.QueryInformationJobObject(job, 1, accounting, 48, null))
                    throw nativeFailure("QueryInformationJobObject");
                return accounting.getInt(40) != 0;
            }
        }
        if (Platform.isMac()) return hasMacMembers();
        if (signalGroup(0)) {
            if (!Platform.isLinux()) return true;
            // SIGKILL has already stopped every member from forking. Linux may retain
            // orphan zombies until PID 1 reaps them; they cannot use the work directory.
            return linuxGroupHasMembers(Path.of("/proc"), delegate.pid(), Posix.INSTANCE::getpgid);
        }
        return false;
    }

    static boolean linuxGroupHasMembers(Path proc, long group, IntUnaryOperator groupOf) throws IOException {
        try (var entries = Files.list(proc)) {
            for (var entry : entries.filter(
                            path -> path.getFileName().toString().matches("[0-9]+"))
                    .toList()) {
                var pid = Integer.parseInt(entry.getFileName().toString());
                try {
                    // getpgid does not require read access to unrelated users' /proc files.
                    if (groupOf.applyAsInt(pid) != group) continue;
                } catch (LastErrorException e) {
                    if (e.getErrorCode() == 3) continue;
                    throw new IOException("Cannot establish process group membership for " + pid, e);
                }
                String stat;
                try {
                    stat = Files.readString(entry.resolve("stat"), StandardCharsets.ISO_8859_1);
                } catch (IOException failure) {
                    try {
                        if (groupOf.applyAsInt(pid) != group) continue;
                    } catch (LastErrorException e) {
                        if (e.getErrorCode() == 3) continue;
                        failure.addSuppressed(e);
                    }
                    throw failure;
                }
                var fields = stat.substring(stat.lastIndexOf(')') + 2).split(" ");
                if (Long.parseLong(fields[2]) == group && !List.of("Z", "X").contains(fields[0])) return true;
            }
            return false;
        }
    }

    private boolean hasMacMembers() throws IOException {
        var count = Mac.INSTANCE.proc_listpgrppids(Math.toIntExact(delegate.pid()), null, 0);
        if (count < 0) throw nativeFailure("list process group");
        try (var pids = new Memory((count + 32L) * Integer.BYTES);
                var info = new Memory(136)) {
            count = Mac.INSTANCE.proc_listpgrppids(Math.toIntExact(delegate.pid()), pids, Math.toIntExact(pids.size()));
            if (count < 0 || count * (long) Integer.BYTES >= pids.size())
                throw new IOException("Cannot enumerate Jenkins process group");
            for (var i = 0; i < count; i++) {
                var pid = pids.getInt(i * (long) Integer.BYTES);
                if (pid == 0) continue;
                var size = Mac.INSTANCE.proc_pidinfo(pid, 3, 0, info, 136);
                if (size == 0 && Native.getLastError() == 3) continue;
                if (size != 136) throw nativeFailure("read process group member");
                // proc_bsdinfo.pbi_status is at offset 4; SZOMB is 5.
                if (info.getInt(4) != 5) return true;
            }
            return false;
        }
    }

    private boolean signalGroup(int signal) throws IOException {
        try {
            Posix.INSTANCE.kill(-Math.toIntExact(delegate.pid()), signal);
            return true;
        } catch (LastErrorException e) {
            if (e.getErrorCode() == 3) return false;
            throw new IOException("Cannot signal Jenkins process group " + delegate.pid() + " with " + signal, e);
        }
    }

    private static IOException nativeFailure(String operation) {
        return new IOException(operation + " failed (native error " + Native.getLastError() + ")");
    }

    interface Posix extends Library {
        Posix INSTANCE = Native.load(Platform.C_LIBRARY_NAME, Posix.class);

        int setsid();

        int getpgid(int pid) throws LastErrorException;

        int kill(int pid, int signal) throws LastErrorException;
    }

    interface Mac extends Library {
        Mac INSTANCE = Native.load("proc", Mac.class);

        int proc_listpgrppids(int group, Pointer buffer, int size);

        int proc_pidinfo(int pid, int flavor, long argument, Pointer buffer, int size);
    }

    private static final class WindowsApi {
        static final Windows INSTANCE = Native.load("kernel32", Windows.class);
    }

    interface Windows extends StdCallLibrary {

        Pointer CreateJobObjectW(Pointer security, WString name);

        Pointer OpenJobObjectW(int access, boolean inherit, WString name);

        Pointer GetCurrentProcess();

        boolean AssignProcessToJobObject(Pointer job, Pointer process);

        boolean TerminateJobObject(Pointer job, int exitCode);

        boolean QueryInformationJobObject(Pointer job, int type, Pointer info, int length, Pointer returnedLength);

        boolean CloseHandle(Pointer handle);
    }

    /** Runs in a separate JVM so joining a session/job cannot affect the Gradle daemon. */
    public static final class Launcher {
        public static void main(String[] args) throws Exception {
            Pointer job = null;
            if (Platform.isWindows()) {
                job = WindowsApi.INSTANCE.CreateJobObjectW(null, new WString(args[0]));
                if (job == null
                        || !WindowsApi.INSTANCE.AssignProcessToJobObject(job, WindowsApi.INSTANCE.GetCurrentProcess()))
                    throw nativeFailure("create Jenkins job");
            } else if (Posix.INSTANCE.setsid() < 0) {
                throw nativeFailure("setsid");
            }
            System.out.println(args[0]);
            System.out.flush();
            if (System.in.read() != '\n') return;
            var command = Arrays.asList(Arrays.copyOfRange(args, 1, args.length));
            var arguments = command.get(0).toLowerCase(Locale.ROOT).endsWith(".bat")
                    ? command
                    : WindowsGradleLauncher.processArguments(command);
            var builder = new ProcessBuilder(arguments).inheritIO();
            // Gradle's launcher options can override JAVA_TOOL_OPTIONS, and daemon JVM
            // arguments can override them again. HotSpot reads _JAVA_OPTIONS last.
            for (var option : List.of("JAVA_TOOL_OPTIONS", "JAVA_OPTS", "GRADLE_OPTS", "_JAVA_OPTIONS")) {
                builder.environment()
                        .merge(option, "-Dorg.gradle.native=false", (existing, required) -> existing + " " + required);
            }
            var child = builder.start();
            var exitCode = child.waitFor();
            if (job != null) WindowsApi.INSTANCE.CloseHandle(job);
            System.exit(exitCode);
        }
    }

    @Override
    public InputStream getInputStream() {
        return delegate.getInputStream();
    }

    @Override
    public InputStream getErrorStream() {
        return delegate.getErrorStream();
    }

    @Override
    public OutputStream getOutputStream() {
        return delegate.getOutputStream();
    }

    @Override
    public int waitFor() throws InterruptedException {
        return delegate.waitFor();
    }

    @Override
    public boolean waitFor(long timeout, TimeUnit unit) throws InterruptedException {
        return delegate.waitFor(timeout, unit);
    }

    @Override
    public int exitValue() {
        return delegate.exitValue();
    }

    @Override
    public boolean isAlive() {
        return delegate.isAlive();
    }

    @Override
    public long pid() {
        return delegate.pid();
    }

    @Override
    public void destroy() {
        delegate.destroy();
    }

    @Override
    public Process destroyForcibly() {
        delegate.destroyForcibly();
        return this;
    }
}
