package org.jenkinsci.gradle.plugins.jpi2;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mockStatic;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.gradle.api.Transformer;
import org.gradle.testfixtures.ProjectBuilder;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

@DisabledOnOs(OS.WINDOWS)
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

    @Test
    void copiesWhenLinkInstallationFailsWithAndWithoutAnExistingLink() throws IOException {
        var source = Files.writeString(tempDir.resolve("archive.hpi"), "cached archive\n");
        var permissions = Files.getPosixFilePermissions(source);
        var task = stagingTask(source);
        task.from(source.toFile());
        var staged = task.getDestinationDir().toPath().resolve(source.getFileName());
        var previousTarget = Files.writeString(tempDir.resolve("previous.hpi"), "previous archive\n");
        var previousPermissions = Files.getPosixFilePermissions(previousTarget);
        var failures = new AtomicInteger();

        try (var ignored = mockStatic(Files.class, invocation -> {
            if (invocation.getMethod().getName().equals("move")
                    && invocation.<Path>getArgument(1).getFileName().equals(staged.getFileName())) {
                failures.incrementAndGet();
                throw new IOException("Simulated failure installing the staged link");
            }
            return invocation.callRealMethod();
        })) {
            runCopyAction(task);
            assertThat(Files.isRegularFile(staged, LinkOption.NOFOLLOW_LINKS)).isTrue();
            assertThat(Files.readString(staged)).isEqualTo("cached archive\n");

            Files.delete(staged);
            Files.createSymbolicLink(staged, previousTarget);
            runCopyAction(task);
            assertThat(Files.isRegularFile(staged, LinkOption.NOFOLLOW_LINKS)).isTrue();
            assertThat(Files.readString(staged)).isEqualTo("cached archive\n");
        }

        assertThat(failures).hasValue(2);
        assertThat(Files.readString(source)).isEqualTo("cached archive\n");
        assertThat(Files.getPosixFilePermissions(source)).isEqualTo(permissions);
        assertThat(Files.readString(previousTarget)).isEqualTo("previous archive\n");
        assertThat(Files.getPosixFilePermissions(previousTarget)).isEqualTo(previousPermissions);
    }

    private StageServerPluginsTask stagingTask(Path source) {
        var project = ProjectBuilder.builder().withProjectDir(tempDir.toFile()).build();
        var task = project.getTasks()
                .register("stagePlugins", StageServerPluginsTask.class)
                .get();
        task.getCachedPluginLinkTargets().set(List.of(source.toString()));
        task.into(tempDir.resolve("plugins").toFile());
        return task;
    }

    private static void runCopyAction(StageServerPluginsTask task) {
        task.getActions().forEach(action -> action.execute(task));
    }
}
