package org.jenkinsci.gradle.plugins.jpi2;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sun.jna.LastErrorException;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class ProcessGroupMembershipTest {
    @TempDir
    Path proc;

    @Test
    void ignoresUnreadableFilesOfUnrelatedProcesses() throws Exception {
        Files.createDirectories(proc.resolve("123/stat"));
        assertThat(ContainedJenkinsProcess.linuxGroupHasMembers(proc, 42, pid -> 999))
                .isFalse();
    }

    @Test
    void retainsUnknownMembersWhenTheirStatCannotBeRead() throws Exception {
        Files.createDirectories(proc.resolve("123/stat"));
        assertThatThrownBy(() -> ContainedJenkinsProcess.linuxGroupHasMembers(proc, 42, pid -> 42))
                .isInstanceOf(IOException.class);
    }

    @Test
    void toleratesAProcessReapedDuringTheRead() throws Exception {
        Files.createDirectories(proc.resolve("123/stat"));
        var queries = new AtomicInteger();
        assertThat(ContainedJenkinsProcess.linuxGroupHasMembers(proc, 42, pid -> {
                    if (queries.getAndIncrement() == 0) return 42;
                    throw new LastErrorException(3);
                }))
                .isFalse();
    }

    @Test
    void rejectsAnUnknownGroupWhenNativeLookupFails() throws Exception {
        Files.createDirectories(proc.resolve("123"));
        assertThatThrownBy(() -> ContainedJenkinsProcess.linuxGroupHasMembers(proc, 42, pid -> {
                    throw new LastErrorException(1);
                }))
                .isInstanceOf(IOException.class);
    }

    @ParameterizedTest
    @CsvSource({"Z,false", "X,false", "R,true", "S,true", "D,true"})
    void distinguishesStoppedMembersFromLiveMembers(String state, boolean live) throws Exception {
        var process = Files.createDirectories(proc.resolve("123"));
        Files.writeString(process.resolve("stat"), "123 (worker (with) spaces)) " + state + " 1 42");
        assertThat(ContainedJenkinsProcess.linuxGroupHasMembers(proc, 42, pid -> 42))
                .isEqualTo(live);
    }
}
