package org.jenkinsci.gradle.plugins.jpi2;

import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.stream.Collectors;
import org.gradle.api.file.FileCopyDetails;
import org.gradle.api.file.RegularFileProperty;
import org.gradle.api.internal.file.copy.CopyAction;
import org.gradle.api.internal.file.copy.FileCopyAction;
import org.gradle.api.internal.file.copy.SyncCopyActionDecorator;
import org.gradle.api.provider.ListProperty;
import org.gradle.api.provider.Provider;
import org.gradle.api.tasks.Input;
import org.gradle.api.tasks.Optional;
import org.gradle.api.tasks.OutputFile;
import org.gradle.api.tasks.Sync;
import org.gradle.api.tasks.WorkResults;
import org.gradle.util.GradleVersion;
import org.gradle.work.DisableCachingByDefault;

/** Stages plugin archives, optionally linking unmodified archives from the Gradle cache. */
@DisableCachingByDefault(because = "Syncs files into the local Jenkins home")
public abstract class StageServerPluginsTask extends Sync {
    private static final String PROPERTY = "org.jenkinsci.gradle.jpi2.symlinkCachedPlugins";
    private static final Path MODULE_FILES = Path.of("modules-2", "files-2.1");

    @Input
    public abstract ListProperty<String> getCachedPluginLinkTargets();

    @Optional
    @OutputFile
    public abstract RegularFileProperty getStagedArchiveManifest();

    void configureCachedPlugins(Provider<List<File>> artifacts) {
        var project = getProject();
        var requested = project.getProviders()
                .gradleProperty(PROPERTY)
                .map(Boolean::parseBoolean)
                .getOrElse(false);
        // Gradle 8.0–8.2 cannot report effective copy permissions through getPermissions().
        var enabled =
                requested && GradleVersion.current().getBaseVersion().compareTo(GradleVersion.version("8.3")) >= 0;
        getInputs().property(PROPERTY, enabled);
        getCachedPluginLinkTargets().convention(List.of());
        getStagedArchiveManifest()
                .convention(project.getLayout()
                        .getBuildDirectory()
                        .file("jenkins/staged-plugin-archives/" + getName() + ".txt"));
        getOutputs().upToDateWhen(task -> !((StageServerPluginsTask) task).hasChangedStagedArchives());
        if (enabled) {
            var roots = new ArrayList<String>();
            roots.add(cacheRoot(
                    project.getGradle().getGradleUserHomeDir().toPath().resolve("caches")));
            var readOnlyCache = project.getProviders()
                    .environmentVariable("GRADLE_RO_DEP_CACHE")
                    .getOrNull();
            if (readOnlyCache != null) {
                roots.add(cacheRoot(Path.of(readOnlyCache)));
            }
            var targets = artifacts.map(files -> files.stream()
                    .map(file -> file.toPath().toAbsolutePath().normalize())
                    .filter(path -> roots.stream().anyMatch(root -> path.startsWith(Path.of(root))))
                    .map(Path::toString)
                    .collect(Collectors.toCollection(ArrayList::new)));
            getCachedPluginLinkTargets().set(targets);
            // Record archive existence during task graph calculation. Cache eviction then invalidates
            // the configuration cache, so Gradle resolves dependencies again before staging.
            dependsOn((Callable<List<Object>>) () -> {
                for (var target : targets.get()) {
                    new File(target).isFile();
                }
                return List.of();
            });
        }
    }

    private static String cacheRoot(Path directory) {
        return directory.toAbsolutePath().normalize().resolve(MODULE_FILES).toString();
    }

    @Override
    protected CopyAction createCopyAction() {
        var directory = getDestinationDir();
        var targets = new HashSet<>(getCachedPluginLinkTargets().get());
        var stagedAsLink = new LinkedHashMap<Path, Boolean>();
        var copy = new FileCopyAction(getFileLookup().getFileResolver(directory));
        // Decorate the copy step inside Sync so each entry retains its final path, duplicate
        // handling and cleanup semantics, even when it is linked instead of copied.
        CopyAction stage = stream -> {
            var linked = new boolean[1];
            var copied = copy.execute(action -> stream.process(details -> {
                if (!details.isDirectory()) {
                    var destination =
                            details.getRelativePath().getFile(directory).toPath();
                    var source = targets.isEmpty() ? null : unfilteredSource(details);
                    // A link exposes the source mode. Applying permissions through it would change the cache.
                    if (source != null
                            && targets.contains(source.toString())
                            && details.getPermissions().toUnixNumeric()
                                    == getFileSystem().getUnixMode(source.toFile())) {
                        var linkResult = stageLink(destination, source);
                        if (linkResult != LinkResult.COPY) {
                            stagedAsLink.put(destination, true);
                            linked[0] |= linkResult == LinkResult.CREATED;
                            return;
                        }
                    }
                    // Only unlink files the stream will actually overwrite. Copying through a link
                    // could overwrite its target or rename it into the staging directory.
                    stagedAsLink.put(destination, false);
                    unlink(destination);
                }
                action.processFile(details);
            }));
            return WorkResults.didWork(linked[0] || copied.getDidWork());
        };
        var sync = new SyncCopyActionDecorator(
                directory, stage, getPreserve(), getDeleter(), getDirectoryFileTreeFactory());
        return stream -> {
            var result = sync.execute(stream);
            if (getStagedArchiveManifest().isPresent()) {
                writeStagedArchives(stagedAsLink);
            }
            return result;
        };
    }

    private static Path unfilteredSource(FileCopyDetails details) {
        try {
            return details.getFile().toPath().toAbsolutePath().normalize();
        } catch (UnsupportedOperationException e) {
            // A filtered copy does not have the same content as the cache file.
            return null;
        }
    }

    private static void unlink(Path destination) {
        try {
            if (Files.isSymbolicLink(destination)) {
                Files.delete(destination);
            }
        } catch (IOException e) {
            throw new UncheckedIOException("Unable to unlink " + destination, e);
        }
    }

    private boolean hasChangedStagedArchives() {
        var manifest = getStagedArchiveManifest().get().getAsFile().toPath();
        if (!Files.isRegularFile(manifest)) {
            return false;
        }
        // Gradle can reuse its output snapshot after a link breaks or after a copy becomes
        // a link to identical bytes. Check only archives this task staged on the previous run.
        try {
            return Files.readAllLines(manifest).stream().anyMatch(StageServerPluginsTask::needsRestaging);
        } catch (IOException | IllegalArgumentException e) {
            getLogger().debug("Unable to check staged plugin archives listed in {}", manifest, e);
            return true;
        }
    }

    private static boolean needsRestaging(String entry) {
        var parts = entry.split(" ", 2);
        if (parts.length != 2) {
            return true;
        }
        var archive = Path.of(URI.create(parts[1]));
        return switch (parts[0]) {
            case "copy" -> Files.isSymbolicLink(archive);
            case "link" -> Files.isSymbolicLink(archive) && !Files.isRegularFile(archive);
            default -> true;
        };
    }

    private void writeStagedArchives(Map<Path, Boolean> stagedAsLink) {
        var manifest = getStagedArchiveManifest().get().getAsFile().toPath();
        try {
            if (stagedAsLink.isEmpty()) {
                Files.deleteIfExists(manifest);
            } else {
                Files.createDirectories(manifest.getParent());
                Files.write(
                        manifest,
                        stagedAsLink.entrySet().stream()
                                .map(entry -> (entry.getValue() ? "link " : "copy ")
                                        + entry.getKey().toUri().toASCIIString())
                                .toList());
            }
        } catch (IOException e) {
            throw new UncheckedIOException("Unable to record staged plugin archives in " + manifest, e);
        }
    }

    private static boolean hasExactName(Path path) throws IOException {
        var name = path.getFileName().toString();
        try (var entries = Files.newDirectoryStream(
                path.getParent(), entry -> entry.getFileName().toString().equals(name))) {
            return entries.iterator().hasNext();
        }
    }

    private LinkResult stageLink(Path destination, Path source) {
        Path temporaryDirectory = null;
        try {
            var existingLink = Files.isSymbolicLink(destination);
            // Check the directory entry itself. Resolving the path can retain the requested casing.
            var caseChanged = (existingLink || Files.isRegularFile(destination, LinkOption.NOFOLLOW_LINKS))
                    && !hasExactName(destination);
            if (existingLink
                    && !caseChanged
                    && Files.readSymbolicLink(destination).equals(source)) {
                return LinkResult.UNCHANGED;
            }
            Files.createDirectories(destination.getParent());
            temporaryDirectory = Files.createTempDirectory(destination.getParent(), ".plugin-link-");
            var temporaryLink = Files.createSymbolicLink(temporaryDirectory.resolve("archive"), source);
            if (caseChanged) {
                // Replacing an alias can leave the old spelling on a case-insensitive filesystem.
                Files.delete(destination);
            }
            Files.move(temporaryLink, destination, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            return LinkResult.CREATED;
        } catch (IOException | UnsupportedOperationException e) {
            getLogger().debug("Unable to link {} to {}, copying instead", destination, source, e);
            return LinkResult.COPY;
        } finally {
            if (temporaryDirectory != null) {
                try {
                    Files.deleteIfExists(temporaryDirectory.resolve("archive"));
                    Files.deleteIfExists(temporaryDirectory);
                } catch (IOException e) {
                    getLogger().debug("Unable to remove temporary plugin link directory {}", temporaryDirectory, e);
                }
            }
        }
    }

    private enum LinkResult {
        COPY,
        UNCHANGED,
        CREATED
    }
}
