package org.jenkinsci.gradle.plugins.jpi2;

import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Collectors;
import org.gradle.api.Action;
import org.gradle.api.Project;
import org.gradle.api.artifacts.Configuration;
import org.gradle.api.artifacts.component.ProjectComponentIdentifier;
import org.gradle.api.file.FileCopyDetails;
import org.gradle.api.provider.Provider;
import org.gradle.api.tasks.Sync;
import org.gradle.api.tasks.TaskProvider;

/** Wires server plugin archives without resolving them during task configuration. */
final class ServerPluginDependencies {
    private ServerPluginDependencies() {}

    static void configure(Sync sync, Configuration configuration, Provider<String> targetExtension) {
        configure(sync, configuration, targetExtension, false);
    }

    static void configure(Sync sync, Configuration configuration, Provider<String> targetExtension, boolean useHpl) {
        var project = sync.getProject();
        // Older configuration-cache codecs cannot restore providers holding resolved-artifact objects.
        var files = project.files(project.provider(() -> archiveArtifacts(project, configuration, useHpl).stream()
                .map(metadata -> metadata.artifact().getFile())
                .collect(Collectors.toList())));
        // Plain artifact files lose the producer tasks of project dependencies.
        files.builtBy(project.provider(() -> archiveArtifacts(project, configuration, useHpl).stream()
                .map(ArtifactMetadata::producer)
                .toList()));
        if (useHpl) {
            var hpls = project.files(project.provider(() -> hplTasks(project, configuration).stream()
                    .map(task -> task.get().getHpl().get().getAsFile())
                    .collect(Collectors.toList())));
            hpls.builtBy(project.provider(() -> hplTasks(project, configuration)));
            sync.from(hpls);
        }
        var names = project.provider(() -> archiveArtifacts(project, configuration, useHpl).stream()
                .collect(Collectors.toMap(
                        metadata -> metadata.artifact().getFile().getAbsolutePath(),
                        metadata -> pluginName(metadata))));
        sync.from(files, spec -> spec.eachFile(new PluginRenamer(names, targetExtension)));
    }

    private static List<ArtifactMetadata> pluginArtifacts(Configuration configuration) {
        configuration.getResolvedConfiguration().rethrowFailure();
        var artifacts = ArtifactMetadata.read(configuration);
        var requests = DependencyRequests.resolved(configuration);
        return artifacts.stream()
                .filter(metadata -> DependencyRequests.pluginArchive(metadata, artifacts, requests))
                .sorted(Comparator.comparing(metadata -> metadata.artifact().getName()))
                .toList();
    }

    private static List<ArtifactMetadata> archiveArtifacts(
            Project project, Configuration configuration, boolean useHpl) {
        return pluginArtifacts(configuration).stream()
                .filter(metadata -> !useHpl || hplTask(project, configuration, metadata) == null)
                .toList();
    }

    static List<TaskProvider<GenerateHplTask>> hplTasks(Project project, Configuration configuration) {
        return pluginArtifacts(configuration).stream()
                .map(metadata -> hplTask(project, configuration, metadata))
                .filter(Objects::nonNull)
                .distinct()
                .toList();
    }

    private static TaskProvider<GenerateHplTask> hplTask(
            Project project, Configuration configuration, ArtifactMetadata metadata) {
        if (!(metadata.artifact().getId().getComponentIdentifier() instanceof ProjectComponentIdentifier local))
            return null;
        var root = (ProjectComponentIdentifier)
                configuration.getIncoming().getResolutionResult().getRoot().getId();
        if (!local.getBuild().equals(root.getBuild())) return null;
        var owner = project.getRootProject().findProject(local.getProjectPath());
        if (owner == null || !owner.getTasks().getNames().contains(GenerateHplTask.TASK_NAME)) return null;
        var extension = owner.getExtensions().findByType(JenkinsPluginExtension.class);
        if (extension == null || !extension.getPluginId().get().equals(pluginName(metadata))) return null;
        var version = PluginVariantMetadata.version(project, metadata.attributes());
        if (version == null || !version.equals(extension.getEffectiveVersion().get())) return null;
        return owner.getTasks().named(GenerateHplTask.TASK_NAME, GenerateHplTask.class);
    }

    private static String pluginName(ArtifactMetadata metadata) {
        var pluginId = metadata.attributes().getAttribute(PluginVariantMetadata.PLUGIN_ID);
        if (pluginId != null) return pluginId;
        var artifact = metadata.artifact();
        return withoutExtension(new DropVersionTransformer(
                        artifact.getName(), artifact.getModuleVersion().getId().getVersion(), "jpi")
                .transform(metadata.fileName()));
    }

    private static String withoutExtension(String name) {
        return name.substring(0, name.lastIndexOf('.'));
    }

    // Earlier Gradle versions cannot invoke a private record constructor when restoring this action.
    private static final class PluginRenamer implements Action<FileCopyDetails> {
        private final Provider<Map<String, String>> names;
        private final Provider<String> targetExtension;
        private transient Map<String, String> resolvedNames;

        private PluginRenamer(Provider<Map<String, String>> names, Provider<String> targetExtension) {
            this.names = names;
            this.targetExtension = targetExtension;
        }

        @Override
        public void execute(FileCopyDetails details) {
            if (resolvedNames == null) resolvedNames = names.get();
            var name = resolvedNames.get(details.getFile().getAbsolutePath());
            if (name != null) details.setName(name + "." + targetExtension.get());
        }
    }
}
