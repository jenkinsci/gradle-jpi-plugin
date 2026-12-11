package org.jenkinsci.gradle.plugins.jpi2;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class WorkDirectoryCleanupTest {
    @Test
    void retriesFilesTemporarilyHeldAfterProcessExit() {
        var attempts = new AtomicInteger();
        WorkDirectoryCleanup.run(
                () -> {
                    if (attempts.incrementAndGet() < 3) throw new IllegalStateException("JAR mapping still open");
                },
                Duration.ofSeconds(1));
        assertThat(attempts).hasValue(3);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void completesBoundedCleanupAndRestoresCancellation(boolean interruptedBeforeCleanup) {
        var attempts = new AtomicInteger();
        if (interruptedBeforeCleanup) Thread.currentThread().interrupt();
        try {
            WorkDirectoryCleanup.run(
                    () -> {
                        if (attempts.incrementAndGet() == 1) {
                            Thread.currentThread().interrupt();
                            throw new IllegalStateException("temporarily locked");
                        }
                    },
                    Duration.ofSeconds(1));
            assertThat(attempts).hasValue(2);
            assertThat(Thread.currentThread().isInterrupted()).isTrue();
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    void preservesTheFirstFailureWhenDeletionRemainsBlocked() {
        var failure = new IllegalStateException("JAR mapping still open");
        var later = new IllegalStateException("still blocked");
        var attempts = new AtomicInteger();
        assertThatThrownBy(() -> WorkDirectoryCleanup.run(
                        () -> {
                            throw attempts.getAndIncrement() == 0 ? failure : later;
                        },
                        Duration.ofMillis(60)))
                .isSameAs(failure);
        assertThat(failure.getSuppressed()).contains(later);
    }
}
