package org.jenkinsci.gradle.plugins.jpi2;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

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
