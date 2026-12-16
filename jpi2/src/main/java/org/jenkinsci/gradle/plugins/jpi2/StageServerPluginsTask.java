package org.jenkinsci.gradle.plugins.jpi2;

import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.stream.Collectors;
import java.util.zip.ZipFile;
import org.gradle.api.Project;
import org.gradle.api.artifacts.ResolveException;
import org.gradle.api.file.ConfigurableFileCollection;
import org.gradle.api.file.FileCollection;
import org.gradle.api.file.FileCopyDetails;
import org.gradle.api.file.RegularFileProperty;
import org.gradle.api.internal.file.copy.CopyAction;
import org.gradle.api.internal.file.copy.FileCopyAction;
import org.gradle.api.internal.file.copy.SyncCopyActionDecorator;
import org.gradle.api.provider.ListProperty;
import org.gradle.api.provider.Property;
import org.gradle.api.provider.Provider;
import org.gradle.api.tasks.Input;
import org.gradle.api.tasks.InputFiles;
import org.gradle.api.tasks.JavaExec;
import org.gradle.api.tasks.LocalState;
import org.gradle.api.tasks.PathSensitive;
import org.gradle.api.tasks.PathSensitivity;
import org.gradle.api.tasks.Sync;
import org.gradle.api.tasks.WorkResults;
import org.gradle.util.GradleVersion;
import org.gradle.work.DisableCachingByDefault;

/** Stages plugin archives, optionally linking unmodified archives from the Gradle cache. */
@DisableCachingByDefault(because = "Syncs files into the local Jenkins home")
public abstract class StageServerPluginsTask extends Sync {
    static final String SYMLINK_CACHED_PLUGINS_PROPERTY = "org.jenkinsci.gradle.jpi2.symlinkCachedPlugins";
    private static final Path MODULE_FILES = Path.of("modules-2", "files-2.1");

    @Input
    public abstract ListProperty<String> getCachedPluginLinkTargets();

    @LocalState
    public abstract RegularFileProperty getStagedArchiveManifest();

    @InputFiles
    @PathSensitive(PathSensitivity.NONE)
    public abstract ConfigurableFileCollection getServerClasspath();

    @Input
    public abstract Property<Boolean> getServerClasspathResolutionSuccessful();

    static Provider<Boolean> symlinkCachedPluginsEnabled(Project project) {
        // Gradle 8.0–8.2 cannot report effective copy permissions through getPermissions().
        var supported = GradleVersion.current().getBaseVersion().compareTo(GradleVersion.version("8.3")) >= 0;
        return project.getProviders()
                .gradleProperty(SYMLINK_CACHED_PLUGINS_PROPERTY)
                .map(value -> supported && Boolean.parseBoolean(value))
                .orElse(false);
    }

    void configureCachedPlugins(Provider<List<File>> artifacts, String launchTask) {
        var project = getProject();
        var enabled = symlinkCachedPluginsEnabled(project).get();
        getInputs().property(SYMLINK_CACHED_PLUGINS_PROPERTY, enabled);
        getCachedPluginLinkTargets().convention(List.of());
        getServerClasspathResolutionSuccessful().convention(true);
        getStagedArchiveManifest()
                .convention(project.getLayout()
                        .getBuildDirectory()
                        .file("jenkins/staged-plugin-archives/" + getName() + ".txt"));
        getOutputs().upToDateWhen(task -> !((StageServerPluginsTask) task).hasChangedStagedArchives());
        if (enabled) {
            var resolution = project.getObjects().property(ServerClasspathResolution.class);
            resolution.set(project.provider(() -> {
                try {
                    // A task-mapped provider would add a dependency on the launch task and form a cycle.
                    var classpath = project.getTasks()
                            .named(launchTask, JavaExec.class)
                            .get()
                            .getClasspath();
                    return new ServerClasspathResolution(
                            classpath, !classpath.getFiles().isEmpty());
                } catch (ResolveException | UncheckedIOException | SecurityException e) {
                    project.getLogger()
                            .debug("Unable to resolve the launch classpath; copying cached plugins instead", e);
                    return new ServerClasspathResolution(project.files(), false);
                }
            }));
            // Keep resolution failures out of file inputs and configuration-cache serialization.
            resolution.finalizeValueOnRead();
            getServerClasspath().from(resolution.map(value -> value.files));
            getServerClasspathResolutionSuccessful().set(resolution.map(value -> value.successful));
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
        var inspection = bundledPlugins();
        var targets = inspection.isPresent()
                ? new HashSet<>(getCachedPluginLinkTargets().get())
                : Set.<String>of();
        var bundledPlugins = inspection.orElseGet(Set::of);
        var stagedArchives = new LinkedHashMap<Path, Path>();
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
                            // Jenkins may overwrite bundled archives through the staged path at startup.
                            && !bundledPlugins.contains(
                                    pluginFileName(destination.getFileName().toString()))
                            && details.getPermissions().toUnixNumeric()
                                    == getFileSystem().getUnixMode(source.toFile())) {
                        var linkResult = stageLink(destination, source);
                        if (linkResult != LinkResult.COPY) {
                            stagedArchives.put(destination, source);
                            linked[0] |= linkResult == LinkResult.CREATED;
                            return;
                        }
                    }
                    // Only unlink files the stream will actually overwrite. Copying through a link
                    // could overwrite its target or rename it into the staging directory.
                    stagedArchives.put(destination, null);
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
                writeStagedArchives(stagedArchives);
            }
            return result;
        };
    }

    private Optional<Set<String>> bundledPlugins() {
        if (!getServerClasspathResolutionSuccessful().getOrElse(true)
                || getServerClasspath().isEmpty()) {
            return Optional.empty();
        }
        var names = new HashSet<String>();
        for (var entry : getServerClasspath()) {
            try (var zip = new ZipFile(entry)) {
                zip.stream()
                        .filter(item -> !item.isDirectory())
                        .map(item -> item.getName())
                        .filter(name ->
                                name.startsWith("WEB-INF/plugins/") || name.startsWith("WEB-INF/detached-plugins/"))
                        .filter(name -> name.endsWith(".jpi") || name.endsWith(".hpi"))
                        .map(name -> pluginFileName(name.substring(name.lastIndexOf('/') + 1)))
                        .forEach(names::add);
            } catch (IOException | SecurityException e) {
                getLogger().debug("Unable to inspect bundled plugins in {}; copying cached plugins instead", entry, e);
                return Optional.empty();
            }
        }
        return Optional.of(names);
    }

    private static String pluginFileName(String name) {
        // Jenkins normalizes hpi to jpi and Windows treats archive names case-insensitively.
        return name.toLowerCase(Locale.ROOT).replaceFirst("\\.hpi$", ".jpi");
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
            return true;
        }
        // Content snapshots cannot detect link/copy transitions or broken links.
        // Check only archives this task staged on the previous run.
        try {
            var entries = Files.readAllLines(manifest);
            // Separate project caches can share this state file while staging into different homes.
            if (entries.isEmpty() || !entries.get(0).equals(stagedDestination())) {
                return true;
            }
            for (var entry : entries.subList(1, entries.size())) {
                if (needsRestaging(entry)) {
                    return true;
                }
            }
            return false;
        } catch (IOException | IllegalArgumentException e) {
            getLogger().debug("Unable to check staged plugin archives listed in {}", manifest, e);
            return true;
        }
    }

    private String stagedDestination() {
        return "destination "
                + getDestinationDir()
                        .toPath()
                        .toAbsolutePath()
                        .normalize()
                        .toUri()
                        .toASCIIString();
    }

    private boolean needsRestaging(String entry) throws IOException {
        var parts = entry.split(" ", 3);
        if (parts.length < 2) {
            return true;
        }
        var archive = Path.of(URI.create(parts[1]));
        if (!archive.normalize()
                .startsWith(getDestinationDir().toPath().toAbsolutePath().normalize())) {
            return true;
        }
        return switch (parts[0]) {
            case "copy" -> parts.length != 2 || Files.isSymbolicLink(archive);
            case "link" ->
                parts.length != 3
                        || !Files.isSymbolicLink(archive)
                        || !Files.isRegularFile(archive)
                        || !Files.readSymbolicLink(archive).equals(Path.of(URI.create(parts[2])));
            default -> true;
        };
    }

    private void writeStagedArchives(Map<Path, Path> stagedArchives) {
        var manifest = getStagedArchiveManifest().get().getAsFile().toPath();
        try {
            Files.createDirectories(manifest.getParent());
            var entries = stagedArchives.entrySet().stream()
                    .map(entry -> (entry.getValue() == null ? "copy " : "link ")
                            + entry.getKey().toUri().toASCIIString()
                            + (entry.getValue() == null
                                    ? ""
                                    : " " + entry.getValue().toUri().toASCIIString()))
                    .collect(Collectors.toCollection(ArrayList::new));
            entries.add(0, stagedDestination());
            Files.write(manifest, entries);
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
            try {
                Files.move(
                        temporaryLink,
                        destination,
                        StandardCopyOption.ATOMIC_MOVE,
                        StandardCopyOption.REPLACE_EXISTING);
            } catch (FileAlreadyExistsException e) {
                // Windows may ignore REPLACE_EXISTING when ATOMIC_MOVE is requested.
                Files.move(temporaryLink, destination, StandardCopyOption.REPLACE_EXISTING);
            }
            return LinkResult.CREATED;
        } catch (IOException | UnsupportedOperationException | SecurityException e) {
            getLogger().debug("Unable to link {} to {}, copying instead", destination, source, e);
            return LinkResult.COPY;
        } finally {
            if (temporaryDirectory != null) {
                try {
                    Files.deleteIfExists(temporaryDirectory.resolve("archive"));
                    Files.deleteIfExists(temporaryDirectory);
                } catch (IOException | SecurityException e) {
                    getLogger().debug("Unable to remove temporary plugin link directory {}", temporaryDirectory, e);
                }
            }
        }
    }

    private static final class ServerClasspathResolution {
        private final FileCollection files;
        private final boolean successful;

        private ServerClasspathResolution(FileCollection files, boolean successful) {
            this.files = files;
            this.successful = successful;
        }
    }

    private enum LinkResult {
        COPY,
        UNCHANGED,
        CREATED
    }
}
