package org.jenkinsci.gradle.plugins.jpi2;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.stream.Collectors;
import org.gradle.api.Project;
import org.gradle.api.attributes.Attribute;
import org.gradle.api.attributes.AttributeContainer;
import org.gradle.api.tasks.TaskProvider;
import org.gradle.api.tasks.bundling.War;

/** Publishes Jenkins identity independently of module coordinates and archive names. */
final class PluginVariantMetadata {
    static final Attribute<String> PLUGIN_ID =
            Attribute.of("org.jenkinsci.gradle.plugins.jpi2.plugin.id", String.class);
    static final Attribute<String> PLUGIN_VERSION =
            Attribute.of("org.jenkinsci.gradle.plugins.jpi2.plugin.version", String.class);
    static final Attribute<String> ARCHIVE_NAME =
            Attribute.of("org.jenkinsci.gradle.plugins.jpi2.plugin.archive", String.class);

    private static final Attribute<String> GIT_VERSION =
            Attribute.of("org.jenkinsci.gradle.plugins.jpi2.plugin.gitVersion", String.class);

    private PluginVariantMetadata() {}

    static String version(Project consumer, AttributeContainer attributes) {
        var encoded = attributes.getAttribute(GIT_VERSION);
        if (encoded == null || encoded.isEmpty()) return attributes.getAttribute(PLUGIN_VERSION);
        var values = Arrays.stream(encoded.split("\\.", -1))
                .map(value -> new String(Base64.getUrlDecoder().decode(value), StandardCharsets.UTF_8))
                .toList();
        return consumer.getProviders()
                .of(GitVersionValueSource.class, spec -> {
                    var parameters = spec.getParameters();
                    parameters.getGitRoot().set(new File(values.get(0)));
                    parameters.getVersionFormat().set(values.get(1));
                    parameters.getVersionPrefix().set(values.get(2));
                    parameters.getAbbrevLength().set(Integer.parseInt(values.get(3)));
                    parameters.getAllowDirty().set(Boolean.parseBoolean(values.get(4)));
                })
                .get()
                .version();
    }

    private static String gitSettings(JenkinsPluginExtension extension) {
        if (extension.getVersionSource().get() != VersionSource.GIT) return "";
        var git = extension.getGitVersion();
        return List.of(
                        git.getGitRoot().get().getAsFile().getAbsolutePath(),
                        git.getVersionFormat().get(),
                        git.getVersionPrefix().get(),
                        git.getAbbrevLength().get().toString(),
                        git.getAllowDirty().get().toString())
                .stream()
                .map(value ->
                        Base64.getUrlEncoder().withoutPadding().encodeToString(value.getBytes(StandardCharsets.UTF_8)))
                .collect(Collectors.joining("."));
    }

    static void configure(Project project, JenkinsPluginExtension extension, TaskProvider<War> archive) {
        project.afterEvaluate(ignored -> project.getConfigurations().configureEach(configuration -> {
            var type = configuration.getAttributes().getAttribute(ArtifactType.ARTIFACT_TYPE_ATTRIBUTE);
            // A custom consumable variant opts in by declaring the Jenkins plugin type.
            if (!configuration.isCanBeConsumed() || type == null || !ArtifactType.DEFAULT.equals(type.getName()))
                return;
            var attributes = configuration.getOutgoing().getAttributes();
            if (!attributes.keySet().contains(PLUGIN_ID))
                attributes.attributeProvider(PLUGIN_ID, extension.getPluginId());
            if (!attributes.keySet().contains(PLUGIN_VERSION)) {
                attributes.attributeProvider(
                        PLUGIN_VERSION,
                        extension
                                .getVersionSource()
                                .flatMap(source -> source == VersionSource.GIT
                                        ? project.provider(() -> "")
                                        : extension.getEffectiveVersion()));
                // Gradle freezes every outgoing variant for Java consumers too. Carry Git
                // settings as data and evaluate them only for a selected plugin dependency.
                if (!attributes.keySet().contains(GIT_VERSION))
                    attributes.attributeProvider(GIT_VERSION, project.provider(() -> gitSettings(extension)));
            }
            if (!configuration.getName().equals("defaultRuntime")
                    && !attributes.keySet().contains(ARCHIVE_NAME))
                attributes.attributeProvider(ARCHIVE_NAME, project.provider(() -> {
                    var ownsArchive = configuration.getAllArtifacts().stream()
                            .flatMap(artifact -> artifact.getBuildDependencies().getDependencies(null).stream())
                            .anyMatch(task -> task.getProject() == project
                                    && task.getName().equals(archive.getName()));
                    return ownsArchive ? archive.get().getArchiveFileName().get() : "";
                }));
        }));
    }
}
