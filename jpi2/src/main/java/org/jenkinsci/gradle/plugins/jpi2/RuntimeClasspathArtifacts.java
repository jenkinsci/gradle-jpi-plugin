package org.jenkinsci.gradle.plugins.jpi2;

import static org.jenkinsci.gradle.plugins.jpi2.ArtifactType.ARTIFACT_TYPE_ATTRIBUTE;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;
import org.gradle.api.Project;
import org.gradle.api.artifacts.Configuration;
import org.gradle.api.artifacts.Dependency;
import org.gradle.api.artifacts.ExternalModuleDependency;
import org.gradle.api.artifacts.ModuleDependency;
import org.gradle.api.artifacts.ProjectDependency;
import org.gradle.api.artifacts.ResolveException;
import org.gradle.api.artifacts.ResolvedArtifact;
import org.gradle.api.artifacts.ResolvedDependency;
import org.gradle.api.artifacts.component.ComponentIdentifier;
import org.gradle.api.artifacts.component.ModuleComponentIdentifier;
import org.gradle.api.artifacts.component.ModuleComponentSelector;
import org.gradle.api.artifacts.component.ProjectComponentIdentifier;
import org.gradle.api.artifacts.component.ProjectComponentSelector;
import org.gradle.api.artifacts.result.ResolvedComponentResult;
import org.gradle.api.artifacts.result.ResolvedDependencyResult;
import org.gradle.api.artifacts.result.UnresolvedDependencyResult;
import org.gradle.api.attributes.Attribute;
import org.gradle.api.attributes.AttributeContainer;
import org.gradle.api.attributes.Category;
import org.gradle.api.attributes.Usage;
import org.gradle.api.file.FileCollection;
import org.gradle.api.internal.artifacts.configurations.ConfigurationInternal;
import org.jetbrains.annotations.NotNull;

/**
 * Resolves the library JARs that should be bundled into the plugin or referenced by HPL.
 */
class RuntimeClasspathArtifacts {
    private final Project project;
    private final Configuration configuration;
    private final Configuration jenkinsCore;
    private final FileCollection bundledLibraries;
    private FileCollection resolvedBundledLibraries;
    private Configuration resolutionTemplate;

    RuntimeClasspathArtifacts(Project project, Configuration configuration, Configuration jenkinsCore) {
        this.project = project;
        this.configuration = configuration;
        this.jenkinsCore = jenkinsCore;
        // Gradle's public API cannot copy resolution rules without also copying callbacks.
        // Keep the rules until after resolution has executed and discarded those callbacks.
        ((ConfigurationInternal) configuration).getResolutionStrategy().setKeepStateRequiredForGraphResolution(true);
        bundledLibraries = project.getObjects().fileCollection().from(project.provider(this::resolveBundledLibraries));
    }

    @NotNull
    FileCollection getBundledLibraries() {
        return bundledLibraries;
    }

    Set<ModuleComponentIdentifier> getBundledModules() {
        resolutionTemplate();
        configuration.getIncoming().getResolutionResult().getAllDependencies().stream()
                .filter(UnresolvedDependencyResult.class::isInstance)
                .map(UnresolvedDependencyResult.class::cast)
                .forEach(dependency -> project.getLogger()
                        .warn(
                                "License metadata is incomplete: {}: {}",
                                dependency.getAttempted().getDisplayName(),
                                dependency.getFailure().getMessage()));
        var components = configuration.getIncoming().getResolutionResult().getAllComponents();
        var external = components.stream()
                .map(ResolvedComponentResult::getId)
                .filter(ModuleComponentIdentifier.class::isInstance)
                .map(ModuleComponentIdentifier.class::cast)
                .collect(Collectors.toMap(
                        id -> new Module(id.getGroup(), id.getModule()), id -> id, (first, last) -> last));
        var plugins = pluginModules();
        var roots = configuration
                .getResolvedConfiguration()
                .getLenientConfiguration()
                .getFirstLevelModuleDependencies();
        var provided = providedArtifacts(roots, plugins, external.keySet());
        var requests = getDirectJarDependencies(roots, provided, plugins, true, external.keySet());
        var libraries = libraryGraph(requests);
        var bundledExternal = libraries.getIncoming().getResolutionResult().getAllComponents().stream()
                .map(ResolvedComponentResult::getId)
                .filter(ModuleComponentIdentifier.class::isInstance)
                .map(ModuleComponentIdentifier.class::cast)
                .collect(Collectors.toMap(
                        id -> new Module(id.getGroup(), id.getModule()), id -> id, (first, last) -> last));
        var libraryRoots =
                libraries.getResolvedConfiguration().getLenientConfiguration().getFirstLevelModuleDependencies();
        return allDependencies(libraryRoots).stream()
                .filter(dependency -> bundledExternal.containsKey(Module.of(dependency)))
                .flatMap(dependency -> artifacts(dependency, true).stream())
                .filter(artifact -> retainedJar(artifact, provided))
                .map(artifact -> bundledExternal.get(Artifact.of(artifact).module()))
                .collect(Collectors.toSet());
    }

    private Set<Module> pluginModules() {
        var resolution = configuration.getIncoming().getResolutionResult();
        return resolution.getAllComponents().stream()
                .filter(component ->
                        !component.getId().equals(resolution.getRoot().getId()))
                .filter(component -> isLocalPlugin(component.getId())
                        || component.getVariants().stream().anyMatch(HpiMetadataRule::isPluginVariant))
                .map(ResolvedComponentResult::getModuleVersion)
                .filter(Objects::nonNull)
                .map(id -> new Module(id.getGroup(), id.getName()))
                .collect(Collectors.toSet());
    }

    private synchronized FileCollection resolveBundledLibraries() {
        if (resolvedBundledLibraries != null) {
            return resolvedBundledLibraries;
        }
        resolutionTemplate();
        var roots = configuration.getResolvedConfiguration().getFirstLevelModuleDependencies();
        var dependencies = allDependencies(roots);
        var plugins = dependencies.stream()
                .filter(this::isJpiPluginDependency)
                .map(Module::of)
                .collect(Collectors.toCollection(HashSet::new));
        plugins.addAll(pluginModules());
        var provided = providedArtifacts(roots, plugins, null);
        var requests = getDirectJarDependencies(roots, provided, plugins, false, Set.of());
        var libraries = libraryGraph(requests);

        // Resolution can reintroduce provided transitives. Versions may differ,
        // but a main JAR never provides a separately requested classifier JAR.
        var providedFiles = libraries.getResolvedConfiguration().getResolvedArtifacts().stream()
                .filter(artifact -> provided.contains(Artifact.of(artifact)))
                .map(artifact -> artifact.getFile())
                .collect(Collectors.toSet());
        resolvedBundledLibraries = libraries.filter(file -> !providedFiles.contains(file));
        return resolvedBundledLibraries;
    }

    private Configuration libraryGraph(List<Dependency> requests) {
        var libraries = resolutionGraph(requests);
        var attributes = libraries.getAttributes();
        attributes.attribute(Usage.USAGE_ATTRIBUTE, project.getObjects().named(Usage.class, Usage.JAVA_RUNTIME));
        attributes.attribute(Category.CATEGORY_ATTRIBUTE, project.getObjects().named(Category.class, Category.LIBRARY));
        attributes.attribute(
                ARTIFACT_TYPE_ATTRIBUTE, project.getObjects().named(ArtifactType.class, ArtifactType.PLUGIN_JAR));
        libraries.shouldResolveConsistentlyWith(configuration);
        return libraries;
    }

    private synchronized Configuration resolutionTemplate() {
        if (resolutionTemplate == null) {
            configuration.getIncoming().getResolutionResult().getAllComponents();
            resolutionTemplate = configuration.copyRecursive();
            // Materialize the copied strategy so later copies receive independent rules.
            resolutionTemplate.getResolutionStrategy();
        }
        return resolutionTemplate;
    }

    private Configuration resolutionGraph(List<? extends Dependency> requests) {
        var graph = resolutionTemplate().copyRecursive(dependency -> false);
        requests.stream().map(Dependency::copy).forEach(graph.getDependencies()::add);
        return graph;
    }

    private record Module(String group, String name) {
        static Module of(ResolvedDependency dependency) {
            return new Module(dependency.getModuleGroup(), dependency.getModuleName());
        }
    }

    @NotNull
    private List<Dependency> getDirectJarDependencies(
            Set<ResolvedDependency> resolvedDependencies,
            Set<Artifact> provided,
            Set<Module> plugins,
            boolean lenient,
            Set<Module> external) {
        var requestedDependencies = configuration.getAllDependencies();

        return resolvedDependencies.stream()
                .flatMap(dependency -> requestedDependencies.stream()
                        .filter(request -> !plugins.contains(Module.of(dependency)) || isSeparateJarRequest(request))
                        .filter(request -> matchesResolvedRequest(dependency, request))
                        .filter(request -> lenient && !external.contains(Module.of(dependency))
                                || artifacts(dependency, lenient).stream()
                                        .anyMatch(artifact ->
                                                retainedJar(artifact, provided) && selects(request, artifact))))
                .distinct()
                .collect(Collectors.toCollection(ArrayList::new));
    }

    private record Artifact(Module module, String name, String classifier, String extension) {
        static Artifact of(ResolvedArtifact artifact) {
            var id = artifact.getModuleVersion().getId();
            return new Artifact(
                    new Module(id.getGroup(), id.getName()),
                    artifact.getName(),
                    artifact.getClassifier() == null ? "" : artifact.getClassifier(),
                    artifact.getExtension());
        }
    }

    private boolean isSeparateJarRequest(Dependency request) {
        if (!(request instanceof ModuleDependency module)) return false;
        return module.getArtifacts().stream()
                .anyMatch(artifact ->
                        "jar".equals(artifact.getExtension() == null ? artifact.getType() : artifact.getExtension())
                                && (artifact.getClassifier() != null
                                                && !artifact.getClassifier().isEmpty()
                                        || artifact.getName() != null
                                                && !artifact.getName().equals(request.getName())));
    }

    private boolean selects(Dependency dependency, ResolvedArtifact artifact) {
        if (!(dependency instanceof ModuleDependency module)
                || module.getArtifacts().isEmpty()) {
            return dependency instanceof ProjectDependency
                    || artifact.getClassifier() == null
                    || artifact.getClassifier().isEmpty()
                    || selectedImplicitArtifacts(dependency).contains(Artifact.of(artifact));
        }
        return module.getArtifacts().stream()
                .anyMatch(request -> Objects.equals(
                                request.getName() == null ? dependency.getName() : request.getName(),
                                artifact.getName())
                        && Objects.toString(request.getClassifier(), "")
                                .equals(Objects.toString(artifact.getClassifier(), ""))
                        && Objects.equals(
                                request.getExtension() == null ? request.getType() : request.getExtension(),
                                artifact.getExtension()));
    }

    private boolean retainedJar(ResolvedArtifact artifact, Set<Artifact> provided) {
        return "jar".equals(artifact.getExtension()) && !provided.contains(Artifact.of(artifact));
    }

    private Set<Artifact> selectedImplicitArtifacts(Dependency request) {
        var selected = resolutionGraph(List.of(request));
        selected.shouldResolveConsistentlyWith(configuration);
        return selected.getResolvedConfiguration().getLenientConfiguration().getFirstLevelModuleDependencies().stream()
                .flatMap(dependency -> artifacts(dependency, true).stream())
                .map(Artifact::of)
                .collect(Collectors.toSet());
    }

    private boolean matchesResolvedRequest(ResolvedDependency dependency, Dependency request) {
        return configuration.getIncoming().getResolutionResult().getRoot().getDependencies().stream()
                .filter(ResolvedDependencyResult.class::isInstance)
                .map(ResolvedDependencyResult.class::cast)
                .filter(edge -> edge.getRequested() instanceof ModuleComponentSelector selector
                                && Objects.equals(request.getGroup(), selector.getGroup())
                                && request.getName().equals(selector.getModule())
                                && request instanceof ExternalModuleDependency external
                                && sameVersionConstraint(external, selector)
                        || edge.getRequested() instanceof ProjectComponentSelector projectSelector
                                && request instanceof ProjectDependency local
                                && Objects.equals(
                                        V2JpiPlugin.getProjectDependencyPath(local), projectSelector.getProjectPath()))
                .anyMatch(edge -> {
                    var selected = edge.getSelected().getModuleVersion();
                    return selected != null
                            && Objects.equals(selected.getGroup(), dependency.getModuleGroup())
                            && selected.getName().equals(dependency.getModuleName());
                });
    }

    private boolean sameVersionConstraint(ExternalModuleDependency request, ModuleComponentSelector selector) {
        var declared = request.getVersionConstraint();
        var resolved = selector.getVersionConstraint();
        return declared.getRequiredVersion().equals(resolved.getRequiredVersion())
                && declared.getPreferredVersion().equals(resolved.getPreferredVersion())
                && declared.getStrictVersion().equals(resolved.getStrictVersion())
                && declared.getRejectedVersions().equals(resolved.getRejectedVersions())
                && Objects.equals(declared.getBranch(), resolved.getBranch());
    }

    private Set<Artifact> providedArtifacts(
            Set<ResolvedDependency> runtimeRoots, Set<Module> plugins, Set<Module> external) {
        var lenient = external != null;
        var provided = new HashSet<Artifact>();
        var core = lenient
                ? jenkinsCore
                        .getResolvedConfiguration()
                        .getLenientConfiguration()
                        .getFirstLevelModuleDependencies()
                : jenkinsCore.getResolvedConfiguration().getFirstLevelModuleDependencies();
        for (var dependency : allDependencies(core)) {
            if (external != null && !external.contains(Module.of(dependency))) continue;
            artifacts(dependency, lenient).stream().map(Artifact::of).forEach(provided::add);
        }
        var directPlugins = runtimeRoots.stream()
                .filter(dependency -> plugins.contains(Module.of(dependency)))
                .map(Module::of)
                .collect(Collectors.toSet());
        // Only declared plugin roots supply libraries. Promoting transitive plugins would
        // discard incoming exclusions and invent providers absent from Plugin-Dependencies.
        var pluginRequests = configuration.getAllDependencies().stream()
                .filter(ModuleDependency.class::isInstance)
                .map(ModuleDependency.class::cast)
                .filter(request -> !isSeparateJarRequest(request))
                .filter(request -> runtimeRoots.stream()
                        .filter(root -> directPlugins.contains(Module.of(root)))
                        .anyMatch(root -> matchesResolvedRequest(root, request)))
                .toList();
        if (pluginRequests.isEmpty()) return provided;
        // The runtime graph merges artifact selectors from all parents. Resolving only the
        // providers keeps a consumer's classifier request out of the provided-artifact set.
        var providerGraph = resolutionGraph(pluginRequests);
        var source = configuration.getAttributes();
        source.keySet().forEach(key -> copyAttribute(providerGraph.getAttributes(), source, key));
        providerGraph.shouldResolveConsistentlyWith(configuration);
        var roots = lenient
                ? providerGraph
                        .getResolvedConfiguration()
                        .getLenientConfiguration()
                        .getFirstLevelModuleDependencies()
                : providerGraph.getResolvedConfiguration().getFirstLevelModuleDependencies();
        allDependencies(roots).stream()
                .filter(dependency -> external == null || external.contains(Module.of(dependency)))
                .filter(dependency -> !plugins.contains(Module.of(dependency)))
                .forEach(dependency -> artifacts(dependency, lenient).stream()
                        .map(Artifact::of)
                        .forEach(provided::add));
        return provided;
    }

    private boolean isLocalPlugin(ComponentIdentifier identifier) {
        if (!(identifier instanceof ProjectComponentIdentifier local)) return false;
        var owner = (ProjectComponentIdentifier)
                configuration.getIncoming().getResolutionResult().getRoot().getId();
        if (!local.getBuild().equals(owner.getBuild())) return false;
        var candidate = project.getRootProject().findProject(local.getProjectPath());
        return candidate != null && candidate.getTasks().getNames().contains(V2JpiPlugin.JPI_TASK);
    }

    private static <T> void copyAttribute(AttributeContainer target, AttributeContainer source, Attribute<T> key) {
        target.attribute(key, source.getAttribute(key));
    }

    private Set<ResolvedArtifact> artifacts(ResolvedDependency dependency, boolean lenient) {
        try {
            return dependency.getModuleArtifacts();
        } catch (ResolveException e) {
            if (!lenient) throw e;
            project.getLogger().warn("License metadata is incomplete: {}: {}", dependency.getName(), e.getMessage());
            return Set.of();
        }
    }

    private Set<ResolvedDependency> allDependencies(Set<ResolvedDependency> roots) {
        var result = new HashSet<ResolvedDependency>();
        roots.forEach(root -> collectAllDependencies(root, result));
        return result;
    }

    private void collectAllDependencies(ResolvedDependency dependency, Set<ResolvedDependency> collector) {
        if (collector.add(dependency))
            dependency.getChildren().forEach(child -> collectAllDependencies(child, collector));
    }

    private boolean isJpiPluginDependency(ResolvedDependency dependency) {
        return dependency.getModuleArtifacts().stream()
                .anyMatch(artifact -> "jpi".equals(artifact.getExtension()) || "hpi".equals(artifact.getExtension()));
    }
}
