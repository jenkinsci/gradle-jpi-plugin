package org.jenkinsci.gradle.plugins.jpi2;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.mockito.Mockito.mockStatic;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFilePermission;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import org.gradle.api.Transformer;
import org.gradle.testfixtures.ProjectBuilder;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

class StageServerPluginsTaskTest {
    @TempDir
    Path tempDir;

    @Test
    void copiesFilteredArchiveWithoutChangingCacheBytes() throws IOException {
        var source = Files.writeString(tempDir.resolve("archive.hpi"), "original\n");
        var task = stagingTask(source);
        task.from(
                source.toFile(),
                spec -> spec.filter((Transformer<String, String>) line -> line.replace("original", "filtered")));

        runCopyAction(task);

        var staged = task.getDestinationDir().toPath().resolve(source.getFileName());
        assertThat(Files.isRegularFile(staged, LinkOption.NOFOLLOW_LINKS)).isTrue();
        assertThat(Files.readString(staged)).isEqualTo("filtered\n");
        assertThat(Files.readString(source)).isEqualTo("original\n");
    }

    @ParameterizedTest
    @CsvSource({
        "createSymbolicLink, false, false",
        "createSymbolicLink, true, false",
        "move, false, false",
        "move, true, false",
        "createSymbolicLink, false, true",
        "createSymbolicLink, true, true",
        "createTempDirectory, false, false",
        "createTempDirectory, true, false",
        "createTempDirectory, false, true",
        "createTempDirectory, true, true"
    })
    void copiesWhenLinkCreationOrInstallationFails(
            String failingOperation, boolean existingLink, boolean securityDenied) throws IOException {
        if (existingLink || failingOperation.equals("move")) {
            assumeTrue(SymlinkSupport.isAvailable(tempDir));
        }
        var directory = Files.createDirectories(tempDir.resolve(failingOperation));
        var source = Files.writeString(directory.resolve("archive.hpi"), "cached archive\n");
        var permissions = posixPermissions(source);
        var task = stagingTask(source);
        task.from(source.toFile());
        var staged = task.getDestinationDir().toPath().resolve(source.getFileName());
        var previousTarget = Files.writeString(directory.resolve("previous.hpi"), "previous archive\n");
        var previousPermissions = posixPermissions(previousTarget);
        var failures = new AtomicInteger();
        if (existingLink) {
            Files.createDirectories(staged.getParent());
            Files.createSymbolicLink(staged, previousTarget);
        }

        try (var ignored = mockStatic(Files.class, invocation -> {
            if (invocation.getMethod().getName().equals(failingOperation)
                    && switch (failingOperation) {
                        case "createTempDirectory" ->
                            invocation.<String>getArgument(1).equals(".plugin-link-");
                        case "createSymbolicLink" ->
                            invocation
                                    .<Path>getArgument(0)
                                    .getFileName()
                                    .toString()
                                    .equals("archive");
                        default -> invocation.<Path>getArgument(1).getFileName().equals(staged.getFileName());
                    }) {
                failures.incrementAndGet();
                if (securityDenied) {
                    throw new SecurityException("Simulated denial in " + failingOperation);
                }
                throw new IOException("Simulated failure in " + failingOperation);
            }
            return invocation.callRealMethod();
        })) {
            runCopyAction(task);
            assertThat(Files.isRegularFile(staged, LinkOption.NOFOLLOW_LINKS)).isTrue();
            assertThat(Files.readString(staged)).isEqualTo("cached archive\n");
        }

        assertThat(failures).hasValue(1);
        assertThat(Files.readString(source)).isEqualTo("cached archive\n");
        assertThat(posixPermissions(source)).isEqualTo(permissions);
        assertThat(Files.readString(previousTarget)).isEqualTo("previous archive\n");
        assertThat(posixPermissions(previousTarget)).isEqualTo(previousPermissions);
    }

    @Test
    void retriesNonAtomicReplacementWhenAtomicMoveRejectsExistingFile() throws IOException {
        assumeTrue(SymlinkSupport.isAvailable(tempDir));
        var source = Files.writeString(tempDir.resolve("archive.hpi"), "cached archive");
        var task = stagingTask(source);
        task.from(source.toFile());
        var staged = task.getDestinationDir().toPath().resolve(source.getFileName());
        Files.createDirectories(staged.getParent());
        Files.copy(source, staged);
        var failures = new AtomicInteger();
        try (var ignored = mockStatic(Files.class, invocation -> {
            if (invocation.getMethod().getName().equals("move")
                    && Arrays.asList(invocation.getArguments()).contains(StandardCopyOption.ATOMIC_MOVE)) {
                failures.incrementAndGet();
                throw new FileAlreadyExistsException(staged.toString());
            }
            return invocation.callRealMethod();
        })) {
            runCopyAction(task);
        }
        assertThat(failures).hasValue(1);
        assertThat(Files.readSymbolicLink(staged)).isEqualTo(source);
        assertThat(Files.readString(source)).isEqualTo("cached archive");
    }

    @Test
    void copiesPluginsBundledInTheWarToProtectCachedArchives() throws IOException {
        var source = Files.writeString(tempDir.resolve("archive.hpi"), "cached archive");
        var war = tempDir.resolve("jenkins.war");
        try (var zip = new JarOutputStream(Files.newOutputStream(war))) {
            zip.putNextEntry(new JarEntry("WEB-INF/plugins/archive.hpi"));
            zip.write("bundled archive".getBytes(StandardCharsets.UTF_8));
            zip.closeEntry();
        }
        var task = stagingTask(source);
        task.getServerClasspath().from(war);
        task.from(source.toFile(), spec -> spec.rename("archive.hpi", "archive.jpi"));
        runCopyAction(task);
        var staged = task.getDestinationDir().toPath().resolve("archive.jpi");
        assertThat(Files.isRegularFile(staged, LinkOption.NOFOLLOW_LINKS)).isTrue();
        Files.writeString(staged, "bundled archive");
        assertThat(Files.readString(source)).isEqualTo("cached archive");
    }

    @ParameterizedTest
    @ValueSource(strings = {"missing", "corrupt", "empty"})
    void copiesWhenWarCannotBeInspected(String mode) throws IOException {
        var source = Files.writeString(tempDir.resolve("archive.hpi"), "cached archive");
        var task = stagingTask(source);
        var war = tempDir.resolve("jenkins.war");
        if (mode.equals("corrupt")) {
            Files.writeString(war, "not a WAR");
        }
        if (mode.equals("empty")) {
            task.getServerClasspath().setFrom(List.of());
        } else {
            task.getServerClasspath().from(war);
        }
        task.from(source.toFile());
        runCopyAction(task);
        var staged = task.getDestinationDir().toPath().resolve("archive.hpi");
        assertThat(Files.isRegularFile(staged, LinkOption.NOFOLLOW_LINKS)).isTrue();
        assertThat(Files.readString(staged)).isEqualTo("cached archive");
        Files.writeString(staged, "server replacement");
        assertThat(Files.readString(source)).isEqualTo("cached archive");
    }

    private static Set<PosixFilePermission> posixPermissions(Path file) throws IOException {
        var view = Files.getFileAttributeView(file, PosixFileAttributeView.class);
        return view == null ? Set.of() : view.readAttributes().permissions();
    }

    private StageServerPluginsTask stagingTask(Path source) throws IOException {
        var project = ProjectBuilder.builder()
                .withProjectDir(source.getParent().toFile())
                .build();
        var task = project.getTasks()
                .register("stagePlugins", StageServerPluginsTask.class)
                .get();
        var war = source.getParent().resolve("inspected.war");
        try (var ignored = new JarOutputStream(Files.newOutputStream(war))) {}
        task.getServerClasspath().from(war);
        task.getCachedPluginLinkTargets().set(List.of(source.toString()));
        task.into(source.getParent().resolve("plugins").toFile());
        return task;
    }

    private static void runCopyAction(StageServerPluginsTask task) {
        task.getActions().forEach(action -> action.execute(task));
    }
}
