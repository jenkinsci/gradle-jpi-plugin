package org.jenkinsci.gradle.plugins.jpi2;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.Map;
import org.gradle.api.DefaultTask;
import org.gradle.testfixtures.ProjectBuilder;
import org.junit.jupiter.api.Test;

class RuntimeClasspathArtifactsTest {
    @Test
    void defersResolutionAndMemoizesBothConsumers() {
        var project = ProjectBuilder.builder().withName("consumer").build();
        var runtime = project.getConfigurations().create("runtime");
        var core = project.getConfigurations().create("core");
        var resolutions = new ArrayList<String>();
        project.getConfigurations()
                .all(configuration ->
                        configuration.getIncoming().beforeResolve(ignored -> resolutions.add(configuration.getName())));
        var artifacts = new RuntimeClasspathArtifacts(project, runtime, core);
        assertThat(resolutions).isEmpty();

        var modules = artifacts.getBundledModules();
        var resolvedCount = resolutions.size();
        assertThat(resolvedCount).isPositive();
        assertThat(artifacts.getBundledModules()).isSameAs(modules);
        artifacts.getBundledLibraries().getFiles();
        artifacts.getBundledLibraries().getFiles();
        assertThat(resolutions).hasSize(resolvedCount);
    }

    @Test
    void detectsProjectPluginsWithoutRealizingTheirArchiveTaskAndRetainsLibrary() {
        var root = ProjectBuilder.builder().withName("root").build();
        var plugin = ProjectBuilder.builder()
                .withParent(root)
                .withName("upstream-plugin")
                .build();
        var library = ProjectBuilder.builder()
                .withParent(root)
                .withName("upstream-library")
                .build();
        var provided = ProjectBuilder.builder()
                .withParent(root)
                .withName("provided-library")
                .build();
        provided.getConfigurations().create("default").getOutgoing().artifact(provided.file("provided.jar"));
        var realized = new ArrayList<String>();
        plugin.getTasks().register("jpi", DefaultTask.class).configure(task -> realized.add(task.getName()));
        plugin.getConfigurations()
                .create("default")
                .getDependencies()
                .add(root.getDependencies().project(Map.of("path", provided.getPath())));
        library.getConfigurations().create("default").getOutgoing().artifact(library.file("library.jar"));
        var runtime = root.getConfigurations().create("runtime");
        var core = root.getConfigurations().create("core");
        runtime.getDependencies().add(root.getDependencies().project(Map.of("path", plugin.getPath())));
        runtime.getDependencies().add(root.getDependencies().project(Map.of("path", library.getPath())));
        runtime.getDependencies().add(root.getDependencies().project(Map.of("path", provided.getPath())));
        var artifacts = new RuntimeClasspathArtifacts(root, runtime, core);

        assertThat(runtime.getIncoming().getResolutionResult().getRoot().getDependencies())
                .hasSize(3);
        assertThat(artifacts.getBundledLibraries().getFiles()).containsExactly(library.file("library.jar"));
        assertThat(realized).isEmpty();
    }
}
