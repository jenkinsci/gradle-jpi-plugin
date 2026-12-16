package org.jenkinsci.gradle.plugins.jpi2;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

final class SymlinkSupport {
    private SymlinkSupport() {}

    static boolean isAvailable(Path directory) throws IOException {
        var target = Files.createTempFile(directory, "symlink-probe-", ".target");
        var link = target.resolveSibling(target.getFileName() + ".link");
        try {
            Files.createSymbolicLink(link, target);
            return true;
        } catch (IOException | UnsupportedOperationException | SecurityException e) {
            return false;
        } finally {
            Files.deleteIfExists(link);
            Files.deleteIfExists(target);
        }
    }
}
