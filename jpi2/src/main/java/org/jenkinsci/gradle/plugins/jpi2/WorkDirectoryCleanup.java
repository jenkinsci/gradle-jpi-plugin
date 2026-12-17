package org.jenkinsci.gradle.plugins.jpi2;

import java.time.Duration;
import java.util.concurrent.TimeUnit;

/** Allows Windows to finish releasing JAR mappings after all launch processes have stopped. */
final class WorkDirectoryCleanup {
    private WorkDirectoryCleanup() {}

    static void run(Runnable delete, Duration timeout) {
        var deadline = System.nanoTime() + timeout.toNanos();
        RuntimeException first = null;
        var interrupted = Thread.interrupted();
        try {
            while (true) {
                try {
                    delete.run();
                    return;
                } catch (RuntimeException failure) {
                    if (first == null) first = failure;
                    else if (first != failure) first.addSuppressed(failure);
                    if (System.nanoTime() >= deadline) throw first;
                    try {
                        TimeUnit.MILLISECONDS.sleep(50);
                    } catch (InterruptedException cancellation) {
                        interrupted = true;
                        first.addSuppressed(cancellation);
                    }
                }
            }
        } finally {
            if (interrupted) Thread.currentThread().interrupt();
        }
    }
}
