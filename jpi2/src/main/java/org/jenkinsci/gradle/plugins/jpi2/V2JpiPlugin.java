package org.jenkinsci.gradle.plugins.jpi2;

import static org.jenkinsci.gradle.plugins.jpi2.ArtifactType.ARTIFACT_TYPE_ATTRIBUTE;

import java.io.File;
import java.util.LinkedHashSet;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;
import org.gradle.api.Plugin;
import org.gradle.api.Project;
import org.gradle.api.Task;
import org.gradle.api.artifacts.Configuration;
import org.gradle.api.artifacts.Dependency;
import org.gradle.api.artifacts.ProjectDependency;
import org.gradle.api.artifacts.component.ProjectComponentIdentifier;
import org.gradle.api.attributes.Category;
import org.gradle.api.attributes.Usage;
import org.gradle.api.file.Directory;
import org.gradle.api.plugins.BasePlugin;
import org.gradle.api.plugins.ExtensionAware;
import org.gradle.api.plugins.GroovyBasePlugin;
import org.gradle.api.plugins.JavaBasePlugin;
import org.gradle.api.plugins.JavaLibraryPlugin;
import org.gradle.api.plugins.JavaPluginExtension;
import org.gradle.api.provider.Provider;
import org.gradle.api.publish.PublishingExtension;
import org.gradle.api.publish.maven.MavenPublication;
import org.gradle.api.publish.maven.plugins.MavenPublishPlugin;
import org.gradle.api.tasks.JavaExec;
import org.gradle.api.tasks.SourceSet;
import org.gradle.api.tasks.SourceSetContainer;
import org.gradle.api.tasks.Sync;
import org.gradle.api.tasks.TaskProvider;
import org.gradle.api.tasks.bundling.Jar;
import org.gradle.api.tasks.bundling.War;
import org.jenkinsci.gradle.plugins.jpi2.localization.LocalizationPlugin;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Gradle plugin for building Jenkins plugins (JPI files).
 */
@SuppressWarnings("unused") // This is tested in an acceptance test
public class V2JpiPlugin implements Plugin<Project> {

    private static final Logger log = LoggerFactory.getLogger(V2JpiPlugin.class);

    /** Task name for creating an exploded JPI directory. */
    public static final String EXPLODED_JPI_TASK = "explodedJpi";
    /** Task name for creating the JPI archive. */
    public static final String JPI_TASK = "jpi";

    @Override
    public void apply(@NotNull Project project) {
        project.getPlugins().apply(JavaLibraryPlugin.class);
        project.getPlugins().apply(MavenPublishPlugin.class);
        RepositoryShortcuts.registerRepositoryShortcuts(project.getRepositories());
        var publishingExtension = project.getExtensions().getByType(PublishingExtension.class);
        RepositoryShortcuts.registerRepositoryShortcuts(publishingExtension.getRepositories(), project);

        var extension = project.getExtensions().create("jenkinsPlugin", JenkinsPluginExtension.class, project);
        ((ExtensionAware) extension)
                .getExtensions()
                .create(
                        "gitVersion",
                        GitVersionExtension.class,
                        project.getObjects(),
                        project.getLayout(),
                        project.getProviders());

        var gitVersion = extension.getGitVersion();
        project.getTasks().register(GenerateGitVersionTask.NAME, GenerateGitVersionTask.class, task -> {
            task.setGroup(BasePlugin.BUILD_GROUP);
            task.setDescription("Writes the Git-derived plugin version and commit hash.");
            task.getGitRoot().set(gitVersion.getGitRoot());
            task.getVersionFormat().set(gitVersion.getVersionFormat());
            task.getVersionPrefix().set(gitVersion.getVersionPrefix());
            task.getAbbrevLength().set(gitVersion.getAbbrevLength());
            task.getAllowDirty().set(gitVersion.getAllowDirty());
            task.getOutputFile().set(gitVersion.getOutputFile());
        });

        var configurations = project.getConfigurations();
        var dependencies = project.getDependencies();

        var serverTaskClasspath = createServerTaskClasspathConfiguration(project);
        var jenkinsVersion = extension.getJenkinsVersion();
        var testHarnessVersion = extension.getTestHarnessVersion();
        var jenkinsCoreCoordinate = jenkinsVersion.map(version -> "org.jenkins-ci.main:jenkins-core:" + version);
        var jenkinsWarCoordinate = jenkinsVersion.map(version -> "org.jenkins-ci.main:jenkins-war:" + version);
        var jenkinsTestHarnessCoordinate =
                testHarnessVersion.map(version -> "org.jenkins-ci.main:jenkins-test-harness:" + version);

        var jenkinsCore = configurations.create("jenkinsCore");
        jenkinsCore.setCanBeConsumed(false);
        configureRuntimeAttributes(project, jenkinsCore);
        var jenkinsCoreAlignment = ConsistentResolution.createAlignment(project, jenkinsCore);

        var runtimeClasspath = configurations.getByName("runtimeClasspath");
        runtimeClasspath.extendsFrom(jenkinsCoreAlignment);
        runtimeClasspath
                .getAttributes()
                .attribute(
                        ARTIFACT_TYPE_ATTRIBUTE,
                        project.getObjects().named(ArtifactType.class, ArtifactType.PLUGIN_JAR));

        var testRuntimeClasspath = configurations.getByName("testRuntimeClasspath");
        testRuntimeClasspath.extendsFrom(jenkinsCoreAlignment);
        testRuntimeClasspath
                .getAttributes()
                .attribute(
                        ARTIFACT_TYPE_ATTRIBUTE,
                        project.getObjects().named(ArtifactType.class, ArtifactType.PLUGIN_JAR));

        var testDefaultRuntime = configurations.create("testDefaultRuntime");
        testDefaultRuntime.setCanBeConsumed(false);
        configureRuntimeAttributes(project, testDefaultRuntime);
        testRuntimeClasspath.getExtendsFrom().forEach(testDefaultRuntime::extendsFrom);
        testDefaultRuntime.extendsFrom(jenkinsCoreAlignment);
        testDefaultRuntime
                .getAttributes()
                .attribute(
                        ARTIFACT_TYPE_ATTRIBUTE, project.getObjects().named(ArtifactType.class, ArtifactType.DEFAULT));

        var defaultRuntime = configurations.create("defaultRuntime");
        // Also consumed by sibling Jenkins plugins to identify their plugin dependencies.
        configureRuntimeAttributes(project, defaultRuntime);
        runtimeClasspath.getExtendsFrom().forEach(defaultRuntime::extendsFrom);
        defaultRuntime.extendsFrom(jenkinsCoreAlignment);
        defaultRuntime
                .getAttributes()
                .attribute(
                        ARTIFACT_TYPE_ATTRIBUTE, project.getObjects().named(ArtifactType.class, ArtifactType.DEFAULT));

        var runtimeClasspathArtifacts = new RuntimeClasspathArtifacts(project, defaultRuntime, jenkinsCore);
        var pomFiles = resolvePomFiles(project, runtimeClasspathArtifacts);
        var licenseTask = project.getTasks()
                .register(GenerateLicenseInfoTask.NAME, GenerateLicenseInfoTask.class, task -> {
                    task.setGroup(BasePlugin.BUILD_GROUP);
                    task.setDescription("Generates license information.");
                    task.getOutputDirectory()
                            .set(project.getLayout().getBuildDirectory().dir("licenses"));
                    task.getPomFiles().from(pomFiles);
                    task.getProjectVersion().set(extension.getEffectiveVersion());
                    task.getProjectName().set(project.getName());
                    task.getProjectGroup()
                            .set(project.provider(() -> project.getGroup().toString()));
                    task.getProjectDescription().set(project.provider(project::getDescription));
                    task.getProjectUrl().set(project.getProviders().gradleProperty("url"));
                });

        var testCompileClasspath = configurations.getByName("testCompileClasspath");
        testCompileClasspath.extendsFrom(jenkinsCoreAlignment);

        JavaPluginExtension ext = project.getExtensions().getByType(JavaPluginExtension.class);
        SourceSetContainer sourceSets = ext.getSourceSets();
        SourceSet main = sourceSets.getByName(SourceSet.MAIN_SOURCE_SET_NAME);
        main.getResources().getSrcDirs().add(project.file("src/main/webapp"));
        project.getPlugins().apply(LocalizationPlugin.class);
        var checkOverlappingSources = project.getTasks()
                .register(CheckOverlappingSourcesTask.NAME, CheckOverlappingSourcesTask.class, task -> {
                    task.setGroup("Verification");
                    task.setDescription(
                            "Checks for overlapping generated Jenkins metadata across main source outputs.");
                    task.getClassesDirs().from(main.getOutput().getClassesDirs());
                    task.getOutputFile()
                            .set(project.getLayout().getBuildDirectory().file("check-overlap/discovered.txt"));
                    task.dependsOn(project.getTasks().named("classes"));
                });
        project.getTasks().named("check", task -> task.dependsOn(checkOverlappingSources));

        var optionalManifest = project.getTasks()
                .register(GenerateOptionalJenkinsManifestTask.NAME, GenerateOptionalJenkinsManifestTask.class, task -> {
                    task.setGroup(BasePlugin.BUILD_GROUP);
                    task.setDescription("Generates optional Jenkins manifest attributes.");
                    task.getInspectionDirectories().from(main.getOutput());
                    task.getPluginDependencies()
                            .set(project.provider(() -> resolvePluginDependencies(project, defaultRuntime)));
                    task.getOutputFile()
                            .set(project.getLayout().getBuildDirectory().file("jenkins-manifests/optional.mf"));
                });
        var optionalManifestFile = optionalManifest.flatMap(GenerateOptionalJenkinsManifestTask::getOutputFile);

        var manifestTask = project.getTasks()
                .register(GenerateJenkinsManifestTask.NAME, GenerateJenkinsManifestTask.class, task -> {
                    task.setGroup(BasePlugin.BUILD_GROUP);
                    task.setDescription("Generates common Jenkins plugin manifest metadata.");
                    task.getOptionalManifest().set(optionalManifestFile);
                    task.getOutputFile()
                            .set(project.getLayout().getBuildDirectory().file("jenkins-manifests/plugin.mf"));
                });
        var manifestFile = manifestTask.flatMap(GenerateJenkinsManifestTask::getOutputFile);

        var jpiTask = project.getTasks()
                .register(
                        JPI_TASK,
                        War.class,
                        new ConfigureJpiAction(project, runtimeClasspathArtifacts.getBundledLibraries(), extension));
        manifestTask.configure(task -> {
            task.getSourceManifest().set(jpiTask.get().getManifest());
            // Resolve dependency notation and file producers before dropping the archive
            // pipeline, so imported manifests retain their producer tasks.
            task.dependsOn(project.provider(() -> {
                var archive = jpiTask.get();
                var prerequisites =
                        new LinkedHashSet<Task>(archive.getTaskDependencies().getDependencies(archive));
                prerequisites.addAll(
                        archive.getInputs().getFiles().getBuildDependencies().getDependencies(archive));
                return prerequisites.stream()
                        .filter(dependency -> !isPackagingTask(dependency))
                        .toList();
            }));
        });
        defaultRuntime.getOutgoing().artifact(jpiTask);
        PluginVariantMetadata.configure(project, extension, jpiTask);
        jpiTask.configure(war -> {
            war.getManifest()
                    .from(
                            optionalManifestFile,
                            merge -> merge.eachEntry(entry -> {
                                if (entry.getValue() == null) {
                                    entry.exclude();
                                }
                            }));
            war.dependsOn(licenseTask);
            war.getInputs().file(manifestFile);
            // Use the same configured source without merging generated output back into its
            // inputs. Resolve absent providers even when shared generation is restored from cache.
            war.doFirst(task -> JenkinsManifestAttributes.resolveProviders(((War) task).getManifest()));
            war.getWebInf().from(licenseTask.flatMap(GenerateLicenseInfoTask::getOutputDirectory));
            war.getArchiveVersion().set(extension.getEffectiveVersion());
            // Gradle's own default for these flipped between the 8.x and 9.x lines; pin them so the
            // archive's bytes (and therefore testServer's build-cache key, which fingerprints this
            // file) don't depend on which Gradle version is running.
            war.setPreserveFileTimestamps(false);
            war.setReproducibleFileOrder(true);
        });
        project.getTasks().named("jar", Jar.class).configure(jarTask -> {
            jarTask.getInputs().file(manifestFile);
            jarTask.getManifest()
                    .from(
                            manifestFile,
                            merge -> merge.eachEntry(entry -> {
                                if (entry.getBaseValue() != null) {
                                    entry.setValue(entry.getBaseValue());
                                }
                            }));
            jarTask.setPreserveFileTimestamps(false);
            jarTask.setReproducibleFileOrder(true);
        });
        Provider<Directory> jpiDirectory =
                project.getLayout().getBuildDirectory().dir("jpi");
        project.getTasks().register(EXPLODED_JPI_TASK, Sync.class, sync -> {
            sync.into(jpiDirectory);
            sync.from(project.zipTree(jpiTask.flatMap(War::getArchiveFile)));
        });
        var generateHpl = project.getTasks().register(GenerateHplTask.TASK_NAME, GenerateHplTask.class, task -> {
            task.setGroup("Jenkins Server");
            task.setDescription("Generate hpl (Hudson plugin link) for running locally");
            task.getHpl()
                    .set(project.getLayout()
                            .getBuildDirectory()
                            .file(extension.getPluginId().map(id -> "hpl/" + id + ".hpl")));
            task.getResourcePath().set(project.file("src/main/webapp"));
            task.getLibraries().from(main.getResources().getSrcDirs());
            task.getLibraries().from(main.getOutput().getClassesDirs());
            task.getLibraries().from(project.provider(main.getOutput()::getResourcesDir));
            task.getLibraries().from(runtimeClasspathArtifacts.getBundledLibraries());
            task.getUpstreamManifest().set(manifestFile);
            task.dependsOn(project.getTasks().named("classes"));
        });
        project.getTasks().named("assemble", task -> task.dependsOn(jpiTask));

        final var projectRoot =
                project.getLayout().getProjectDirectory().getAsFile().getAbsolutePath();
        final var workDir = WorkDirectorySettings.getWorkDir(project, extension, projectRoot);
        final var serverPort = project.getProviders().gradleProperty("server.port");
        final var launchDir = WorkDirectorySettings.getLaunchDir(project);
        final var prepareServer = createPrepareServerTask(project, workDir, defaultRuntime, jpiTask);
        final var prepareRun = createPrepareRunTask(project, workDir, defaultRuntime, generateHpl);

        project.getTasks()
                .register(
                        "server",
                        JavaExec.class,
                        new ServerAction(serverTaskClasspath, workDir, serverPort, launchDir, prepareServer));
        project.getTasks()
                .register(
                        "hplRun",
                        JavaExec.class,
                        new ServerAction(serverTaskClasspath, workDir, serverPort, launchDir, prepareRun));
        project.getPlugins().withType(JavaBasePlugin.class, new SezpozJavaAction(project));
        project.getPlugins().withType(GroovyBasePlugin.class, new SezpozGroovyAction(project));
        AccessModifierConfigurer.configure(project);

        /*
         * We want sezpoz to be the last annotation processor.
         * If other annotation processors contribute methods/controllers that sezpoz expects, this will ensure it happens.
         */
        var lastAnnotationProcessor = project.getConfigurations().create("lastAnnotationProcessor");
        lastAnnotationProcessor.setCanBeConsumed(false);
        lastAnnotationProcessor.setCanBeResolved(false);
        project.getDependencies().add("lastAnnotationProcessor", "net.java.sezpoz:sezpoz:1.13");
        project.getDependencies().add("lastAnnotationProcessor", jenkinsCoreCoordinate);
        project.getConfigurations().getByName("annotationProcessor").extendsFrom(lastAnnotationProcessor);
        lastAnnotationProcessor.extendsFrom(jenkinsCoreAlignment);

        dependencies.add("compileOnly", jenkinsCoreCoordinate);
        dependencies.add("compileOnly", "jakarta.servlet:jakarta.servlet-api:5.0.0");
        dependencies.add(serverTaskClasspath.getName(), jenkinsWarCoordinate);

        dependencies.add("testImplementation", jenkinsCoreCoordinate);
        dependencies.add("testImplementation", jenkinsWarCoordinate);
        dependencies.add("testImplementation", jenkinsTestHarnessCoordinate);
        dependencies.add("testImplementation", "org.junit.jupiter:junit-jupiter");
        dependencies.add("testRuntimeOnly", "org.junit.platform:junit-platform-launcher");

        TestHarnessConfigurer.configure(project, testDefaultRuntime);

        dependencies.add(jenkinsCore.getName(), jenkinsCoreCoordinate);

        dependencies.getComponents().all(HpiMetadataRule.class);
        dependencies
                .getAttributesSchema()
                .attribute(ARTIFACT_TYPE_ATTRIBUTE)
                .getDisambiguationRules()
                .add(ArtifactTypeDisambiguationRule.class);
        var publicationName = PublishingConfigurer.configure(project, jpiTask, defaultRuntime, extension);

        var publishing = project.getExtensions().getByType(PublishingExtension.class);
        var resolveVersion = project.getTasks().register("resolvePluginVersion", task -> {
            task.doFirst(t -> {
                if (extension.getVersionSource().get() != VersionSource.PROJECT) {
                    var v = extension.getEffectiveVersion().get();
                    publishing
                            .getPublications()
                            .withType(MavenPublication.class)
                            .configureEach(pub -> pub.setVersion(v));
                }
            });
        });
        var capitalizedName = publicationName.isEmpty()
                ? publicationName
                : publicationName.substring(0, 1).toUpperCase() + publicationName.substring(1);
        project.getTasks()
                .named("generatePomFileFor" + capitalizedName + "Publication")
                .configure(t -> t.dependsOn(resolveVersion));
        project.getTasks()
                .named("generateMetadataFileFor" + capitalizedName + "Publication")
                .configure(t -> t.dependsOn(resolveVersion));

        ServerVerificationConfigurer.configure(
                project, serverTaskClasspath, prepareServer, prepareRun, main, runtimeClasspathArtifacts);
        project.getTasks()
                .named(
                        "testHplRun",
                        TestServerTask.class,
                        task -> task.getReferencedFiles()
                                .from(project.provider(
                                        () -> ServerPluginDependencies.hplTasks(project, defaultRuntime).stream()
                                                .map(provider -> provider.get().getLibraries())
                                                .collect(Collectors.toList()))));
    }

    private static boolean isPackagingTask(Object dependency) {
        String name;
        if (dependency instanceof TaskProvider<?> provider) {
            name = provider.getName();
        } else if (dependency instanceof Task task) {
            name = task.getName();
        } else if (dependency instanceof CharSequence text) {
            var path = text.toString();
            name = path.substring(path.lastIndexOf(':') + 1);
        } else {
            return false;
        }
        return Set.of(
                        "jar",
                        JPI_TASK,
                        EXPLODED_JPI_TASK,
                        GenerateLicenseInfoTask.NAME,
                        GenerateJenkinsManifestTask.NAME)
                .contains(name);
    }

    @NotNull
    private static TaskProvider<Sync> createPrepareServerTask(
            @NotNull Project project,
            Provider<String> workDir,
            Configuration defaultRuntime,
            TaskProvider<War> jpiTaskProvider) {
        return project.getTasks()
                .register(
                        "prepareServer",
                        Sync.class,
                        new ConfigurePrepareServerAction(
                                jpiTaskProvider,
                                workDir,
                                defaultRuntime,
                                jpiTaskProvider.flatMap(War::getArchiveFileName),
                                project.getExtensions()
                                        .getByType(JenkinsPluginExtension.class)
                                        .getPluginId(),
                                project.getExtensions()
                                        .getByType(JenkinsPluginExtension.class)
                                        .getArchiveExtension()));
    }

    @NotNull
    private static TaskProvider<Sync> createPrepareRunTask(
            @NotNull Project project,
            Provider<String> workDir,
            Configuration defaultRuntime,
            TaskProvider<GenerateHplTask> hplTaskProvider) {
        return project.getTasks()
                .register(
                        "prepareRun",
                        Sync.class,
                        new ConfigurePrepareRunAction(hplTaskProvider, workDir, defaultRuntime));
    }

    static String getProjectDependencyPath(ProjectDependency projectDependency) {
        try {
            var getPath = projectDependency.getClass().getMethod("getPath");
            var projectPath = getPath.invoke(projectDependency);
            if (projectPath instanceof String path) {
                return path;
            }
        } catch (ReflectiveOperationException ignored) {
            // Fall through to older Gradle APIs.
        }

        try {
            var getDependencyProject = projectDependency.getClass().getMethod("getDependencyProject");
            var dependencyProject = getDependencyProject.invoke(projectDependency);
            if (dependencyProject instanceof Project project) {
                return project.getPath();
            }
        } catch (ReflectiveOperationException ignored) {
            return null;
        }

        return null;
    }

    @NotNull
    private static Configuration createServerTaskClasspathConfiguration(@NotNull Project project) {
        return project.getConfigurations().create("serverTaskClasspath", c -> {
            c.setCanBeConsumed(false);
            c.setTransitive(false);
            configureRuntimeAttributes(project, c);
        });
    }

    private static void configureRuntimeAttributes(Project project, Configuration configuration) {
        configuration
                .getAttributes()
                .attribute(Usage.USAGE_ATTRIBUTE, project.getObjects().named(Usage.class, Usage.JAVA_RUNTIME))
                .attribute(Category.CATEGORY_ATTRIBUTE, project.getObjects().named(Category.class, Category.LIBRARY));
    }

    @NotNull
    private static Provider<Set<File>> resolvePomFiles(
            @NotNull Project project, RuntimeClasspathArtifacts runtimeClasspathArtifacts) {
        return project.provider(() -> {
            var pomCoordinates = runtimeClasspathArtifacts.getBundledModules().stream()
                    .map(id -> id.getGroup() + ":" + id.getModule() + ":" + id.getVersion() + "@pom")
                    .distinct()
                    .toList();

            var deps = pomCoordinates.stream()
                    .map(coord -> project.getDependencies().create(coord))
                    .toArray(Dependency[]::new);

            var detached = project.getConfigurations().detachedConfiguration(deps);
            detached.getAttributes()
                    .attribute(Usage.USAGE_ATTRIBUTE, project.getObjects().named(Usage.class, Usage.JAVA_RUNTIME));

            var artifacts = detached.getIncoming()
                    .artifactView(view -> view.setLenient(true))
                    .getArtifacts();
            for (var failure : artifacts.getFailures()) {
                project.getLogger().warn("License metadata is incomplete: {}", failure.getMessage());
            }
            return artifacts.getArtifactFiles().getFiles();
        });
    }

    private static String getVersionFromProperties(
            @NotNull Project project, String propertyName, String defaultVersion) {
        Provider<String> myProperty = project.getProviders().gradleProperty(propertyName);
        return myProperty.getOrElse(defaultVersion);
    }

    @Nullable
    static String resolvePluginDependencies(@NotNull Project project, @NotNull Configuration defaultRuntime) {
        var pluginArtifacts = ArtifactMetadata.read(defaultRuntime);
        var pluginDependencies = DependencyRequests.plugins(defaultRuntime).stream()
                .map(it -> {
                    // Project graph variants expose configuration attributes; artifact
                    // variants also carry the producer's outgoing Jenkins identity.
                    var attributes = pluginArtifacts.stream()
                            .filter(metadata -> metadata.artifact()
                                    .getId()
                                    .getComponentIdentifier()
                                    .equals(it.getSelected().getId()))
                            .filter(metadata -> metadata.matches(it.getResolvedVariant()))
                            .filter(metadata -> metadata.pluginArchive(pluginArtifacts))
                            .map(ArtifactMetadata::attributes)
                            .findFirst()
                            .orElse(it.getResolvedVariant().getAttributes());
                    var id = attributes.getAttribute(PluginVariantMetadata.PLUGIN_ID);
                    var version = PluginVariantMetadata.version(project, attributes);
                    var module = it.getSelected().getModuleVersion();
                    if (id != null && version != null) return id + ":" + version;
                    if (it.getSelected().getId() instanceof ProjectComponentIdentifier local) {
                        var owner = (ProjectComponentIdentifier) defaultRuntime
                                .getIncoming()
                                .getResolutionResult()
                                .getRoot()
                                .getId();
                        if (local.getBuild().equals(owner.getBuild())) {
                            var producer = project.getRootProject().findProject(local.getProjectPath());
                            var extension = producer == null
                                    ? null
                                    : producer.getExtensions().findByType(JenkinsPluginExtension.class);
                            if (extension != null)
                                return extension.getPluginId().get() + ":"
                                        + extension.getEffectiveVersion().get();
                        }
                    }
                    return module == null ? null : module.getName() + ":" + module.getVersion();
                })
                .filter(Objects::nonNull)
                .distinct()
                .toList();

        return pluginDependencies.isEmpty() ? null : String.join(",", pluginDependencies);
    }
}
