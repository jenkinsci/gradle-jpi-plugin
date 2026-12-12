package org.jenkinsci.gradle.plugins.jpi2;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.io.File;
import java.util.ArrayList;
import java.util.Set;
import java.util.concurrent.Callable;
import org.gradle.api.DefaultTask;
import org.gradle.api.Project;
import org.gradle.api.artifacts.Configuration;
import org.gradle.api.artifacts.Dependency;
import org.gradle.api.artifacts.DependencySet;
import org.gradle.api.artifacts.ModuleVersionIdentifier;
import org.gradle.api.artifacts.ProjectDependency;
import org.gradle.api.artifacts.ResolvableDependencies;
import org.gradle.api.artifacts.ResolvedArtifact;
import org.gradle.api.artifacts.ResolvedConfiguration;
import org.gradle.api.artifacts.ResolvedDependency;
import org.gradle.api.artifacts.ResolvedModuleVersion;
import org.gradle.api.artifacts.component.ComponentArtifactIdentifier;
import org.gradle.api.artifacts.component.ProjectComponentIdentifier;
import org.gradle.api.artifacts.result.ResolutionResult;
import org.gradle.api.artifacts.result.ResolvedComponentResult;
import org.gradle.api.attributes.AttributeContainer;
import org.gradle.api.file.FileCollection;
import org.gradle.api.internal.artifacts.configurations.ConfigurationInternal;
import org.gradle.api.internal.artifacts.configurations.ResolutionStrategyInternal;
import org.gradle.api.specs.Spec;
import org.gradle.testfixtures.ProjectBuilder;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentMatchers;

class RuntimeClasspathArtifactsTest {

    @Test
    void defersResolutionUntilFilesAreRequestedAndSharesTheResult() {
        var fixture = fixture(Set.of(), Set.of(), Set.of());
        var libraries = fixture.artifacts().getBundledLibraries();
        verifyNoInteractions(fixture.runtime());

        libraries.getFiles();
        fixture.artifacts().getBundledLibraries().getFiles();

        verify(fixture.runtime()).copyRecursive();
    }

    @Test
    void doesNotRealizeProjectJpiTaskWhenCheckingDependencyType() {
        var rootProject = ProjectBuilder.builder().withName("root").build();
        var pluginProject = ProjectBuilder.builder()
                .withParent(rootProject)
                .withName("upstream-plugin")
                .build();
        var libraryProject = ProjectBuilder.builder()
                .withParent(rootProject)
                .withName("upstream-library")
                .build();
        var project = mock(Project.class);
        when(project.getRootProject()).thenReturn(rootProject);

        var realizedTasks = new ArrayList<String>();
        var jpiTask = pluginProject.getTasks().register("jpi", DefaultTask.class);
        jpiTask.configure(task -> realizedTasks.add(task.getName()));

        var pluginDependency = projectDependency("org.example", "upstream-plugin");
        var libraryDependency = projectDependency("org.example", "upstream-library");
        var fixture = fixture(
                project,
                Set.of(
                        resolvedDependency("org.example", "upstream-plugin", "jar", "upstream-plugin.jar", Set.of()),
                        resolvedDependency("org.example", "upstream-library", "jar", "upstream-library.jar", Set.of())),
                Set.of(),
                Set.of(pluginDependency, libraryDependency),
                Set.of(
                        projectArtifact("org.example", "upstream-plugin", pluginProject.getPath()),
                        projectArtifact("org.example", "upstream-library", libraryProject.getPath())));

        fixture.artifacts().getBundledLibraries().getFiles();

        assertThat(realizedTasks).isEmpty();
    }

    private static Fixture fixture(
            Set<ResolvedDependency> runtimeDependencies,
            Set<ResolvedDependency> coreDependencies,
            Set<Dependency> requestedDependencies) {
        return fixture(mock(Project.class), runtimeDependencies, coreDependencies, requestedDependencies, Set.of());
    }

    private static Fixture fixture(
            Project project,
            Set<ResolvedDependency> runtimeDependencies,
            Set<ResolvedDependency> coreDependencies,
            Set<Dependency> requestedDependencies,
            Set<ResolvedArtifact> runtimeArtifacts) {
        var runtime = configuration(runtimeDependencies, runtimeArtifacts);
        var core = configuration(coreDependencies);
        var dependencySet = mock(DependencySet.class);
        var detached = mock(Configuration.class);
        var template = mock(Configuration.class);
        var attributes = mock(AttributeContainer.class);
        var providerProject = ProjectBuilder.builder().build();
        when(project.getObjects()).thenReturn(providerProject.getObjects());
        when(project.provider(ArgumentMatchers.<Callable<FileCollection>>any()))
                .thenAnswer(invocation -> providerProject.provider(invocation.getArgument(0)));
        when(runtime.getAllDependencies()).thenReturn(dependencySet);
        when(dependencySet.stream()).thenAnswer(ignored -> requestedDependencies.stream());
        when(runtime.copyRecursive()).thenReturn(template);
        when(template.copyRecursive(ArgumentMatchers.<Spec<Dependency>>any())).thenReturn(detached);
        when(detached.getDependencies()).thenReturn(mock(DependencySet.class));
        var incoming = mock(ResolvableDependencies.class);
        var resolution = mock(ResolutionResult.class);
        when(runtime.getIncoming()).thenReturn(incoming);
        when(incoming.getResolutionResult()).thenReturn(resolution);
        when(resolution.getRoot()).thenReturn(mock(ResolvedComponentResult.class));
        when(detached.getAttributes()).thenReturn(attributes);
        var resolvedRuntime = runtime.getResolvedConfiguration();
        when(detached.getResolvedConfiguration()).thenReturn(resolvedRuntime);
        when(detached.filter(ArgumentMatchers.<Spec<File>>any())).thenReturn(providerProject.files());
        var artifacts = new RuntimeClasspathArtifacts(project, runtime, core);
        clearInvocations(runtime);
        return new Fixture(artifacts, runtime, detached);
    }

    private static Configuration configuration(Set<ResolvedDependency> dependencies) {
        return configuration(dependencies, Set.of());
    }

    private static Configuration configuration(
            Set<ResolvedDependency> dependencies, Set<ResolvedArtifact> resolvedArtifacts) {
        var configuration = mock(ConfigurationInternal.class);
        when(configuration.getResolutionStrategy()).thenReturn(mock(ResolutionStrategyInternal.class));
        var resolved = mock(ResolvedConfiguration.class);
        when(configuration.getResolvedConfiguration()).thenReturn(resolved);
        when(resolved.getFirstLevelModuleDependencies()).thenReturn(dependencies);
        when(resolved.getResolvedArtifacts()).thenReturn(resolvedArtifacts);
        return configuration;
    }

    private static ResolvedArtifact projectArtifact(String group, String name, String projectPath) {
        var artifact = mock(ResolvedArtifact.class);
        var componentIdentifier = mock(ProjectComponentIdentifier.class);
        when(componentIdentifier.getProjectPath()).thenReturn(projectPath);
        var artifactIdentifier = mock(ComponentArtifactIdentifier.class);
        when(artifactIdentifier.getComponentIdentifier()).thenReturn(componentIdentifier);
        when(artifact.getId()).thenReturn(artifactIdentifier);
        var moduleVersionIdentifier = mock(ModuleVersionIdentifier.class);
        when(moduleVersionIdentifier.getGroup()).thenReturn(group);
        when(moduleVersionIdentifier.getName()).thenReturn(name);
        var moduleVersion = mock(ResolvedModuleVersion.class);
        when(moduleVersion.getId()).thenReturn(moduleVersionIdentifier);
        when(artifact.getModuleVersion()).thenReturn(moduleVersion);
        return artifact;
    }

    private static ResolvedDependency resolvedDependency(
            String group, String name, String extension, String fileName, Set<ResolvedDependency> children) {
        var dependency = mock(ResolvedDependency.class);
        var artifact = mock(ResolvedArtifact.class);
        when(dependency.getModuleGroup()).thenReturn(group);
        when(dependency.getModuleName()).thenReturn(name);
        when(dependency.getChildren()).thenReturn(children);
        when(dependency.getModuleArtifacts()).thenReturn(Set.of(artifact));
        when(artifact.getExtension()).thenReturn(extension);
        when(artifact.getFile()).thenReturn(new File(fileName));
        when(artifact.getId()).thenReturn(mock(ComponentArtifactIdentifier.class));
        var moduleId = mock(ModuleVersionIdentifier.class);
        when(moduleId.getGroup()).thenReturn(group);
        when(moduleId.getName()).thenReturn(name);
        var moduleVersion = mock(ResolvedModuleVersion.class);
        when(moduleVersion.getId()).thenReturn(moduleId);
        when(artifact.getModuleVersion()).thenReturn(moduleVersion);
        return dependency;
    }

    private static ProjectDependency projectDependency(String group, String name) {
        var dependency = mock(ProjectDependency.class);
        when(dependency.getGroup()).thenReturn(group);
        when(dependency.getName()).thenReturn(name);
        return dependency;
    }

    private record Fixture(RuntimeClasspathArtifacts artifacts, Configuration runtime, Configuration detached) {}
}
