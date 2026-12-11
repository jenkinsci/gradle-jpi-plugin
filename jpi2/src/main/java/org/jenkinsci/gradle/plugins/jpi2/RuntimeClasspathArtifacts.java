package org.jenkinsci.gradle.plugins.jpi2;

import static org.jenkinsci.gradle.plugins.jpi2.ArtifactType.ARTIFACT_TYPE_ATTRIBUTE;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;
import org.gradle.api.Project;
import org.gradle.api.artifacts.Configuration;
import org.gradle.api.artifacts.Dependency;
import org.gradle.api.artifacts.ExternalModuleDependency;
import org.gradle.api.artifacts.ModuleDependency;
import org.gradle.api.artifacts.ResolvedArtifact;
import org.gradle.api.artifacts.component.ModuleComponentIdentifier;
import org.gradle.api.artifacts.component.ProjectComponentIdentifier;
import org.gradle.api.artifacts.result.ResolvedDependencyResult;
import org.gradle.api.artifacts.result.UnresolvedDependencyResult;
import org.gradle.api.attributes.Attribute;
import org.gradle.api.attributes.AttributeContainer;
import org.gradle.api.attributes.Category;
import org.gradle.api.attributes.Usage;
import org.gradle.api.file.FileCollection;
import org.gradle.api.internal.artifacts.configurations.ConfigurationInternal;

/** Resolves the library JARs that should be bundled into the plugin or referenced by HPL. */
class RuntimeClasspathArtifacts {
    private final Project project;
    private final Configuration configuration;
    private final Configuration jenkinsCore;
    private final FileCollection bundledLibraries;
    private FileCollection resolvedBundledLibraries;
    private Configuration resolutionTemplate;
    private Selection selection;
    private Set<ModuleComponentIdentifier> bundledModules;

    RuntimeClasspathArtifacts(Project project, Configuration configuration, Configuration jenkinsCore) {
        this.project = project;
        this.configuration = configuration;
        this.jenkinsCore = jenkinsCore;
        // Copy rules after resolution has consumed callbacks, without losing those rules.
        ((ConfigurationInternal) configuration).getResolutionStrategy().setKeepStateRequiredForGraphResolution(true);
        bundledLibraries = project.getObjects().fileCollection().from(project.provider(this::resolveBundledLibraries));
    }

    FileCollection getBundledLibraries() {
        return bundledLibraries;
    }

    synchronized Set<ModuleComponentIdentifier> getBundledModules() {
        if (bundledModules == null) {
            bundledModules = selection().artifacts().stream()
                    .map(ArtifactMetadata::artifact)
                    .map(artifact -> artifact.getId().getComponentIdentifier())
                    .filter(ModuleComponentIdentifier.class::isInstance)
                    .map(ModuleComponentIdentifier.class::cast)
                    .collect(Collectors.toUnmodifiableSet());
        }
        return bundledModules;
    }

    private synchronized FileCollection resolveBundledLibraries() {
        if (resolvedBundledLibraries == null) {
            var selected = selection();
            // Metadata remains useful when a JAR is unavailable; packaging must report failures.
            for (var graph : selected.graphs()) graph.getResolvedConfiguration().rethrowFailure();
            var localFiles = selected.libraries()
                    .getIncoming()
                    .artifactView(view -> view.componentFilter(id ->
                            !(id instanceof ModuleComponentIdentifier) && !(id instanceof ProjectComponentIdentifier)))
                    .getFiles();
            resolvedBundledLibraries = project.files(
                            selected.artifacts().stream()
                                    .map(metadata -> metadata.artifact().getFile())
                                    .toList(),
                            localFiles)
                    .builtBy(selected.libraries());
        }
        return resolvedBundledLibraries;
    }

    private synchronized Selection selection() {
        if (selection != null) return selection;
        resolutionTemplate();
        var resolution = configuration.getIncoming().getResolutionResult();
        resolution.getAllDependencies().stream()
                .filter(UnresolvedDependencyResult.class::isInstance)
                .map(UnresolvedDependencyResult.class::cast)
                .forEach(dependency -> project.getLogger()
                        .warn(
                                "License metadata is incomplete: {}: {}",
                                dependency.getAttempted().getDisplayName(),
                                dependency.getFailure().getMessage()));
        var declarations = configuration.getAllDependencies().stream()
                .flatMap(request -> DependencyRequests.split(request).stream())
                .toList();
        var requestsByDeclaration = DependencyRequests.resolved(configuration, declarations);
        var runtimeArtifacts = ArtifactMetadata.read(configuration);
        var pluginRequests = new ArrayList<Dependency>();
        var ordinaryRequests = new ArrayList<Dependency>();
        var selectedArtifacts = new HashMap<Dependency, List<ArtifactMetadata>>();
        for (var request : declarations) {
            var matches = requestsByDeclaration.get(request);
            var explicit = request instanceof ModuleDependency module
                    && !module.getArtifacts().isEmpty();
            var plugin = matches.stream()
                    .anyMatch(edge -> DependencyRequests.pluginRequest(request, edge)
                            || !DependencyRequests.explicitLibrary(request) && isLocalPlugin(edge));
            if (plugin) {
                pluginRequests.add(request);
            } else {
                ordinaryRequests.add(request);
                selectedArtifacts.put(
                        request,
                        runtimeArtifacts.stream()
                                .filter(metadata -> matches.stream()
                                        .anyMatch(edge -> edge.getSelected()
                                                        .getId()
                                                        .equals(metadata.artifact()
                                                                .getId()
                                                                .getComponentIdentifier())
                                                && (explicit || metadata.matches(edge.getResolvedVariant()))))
                                .filter(metadata -> selects(request, metadata.artifact()))
                                .toList());
            }
        }
        var graphs = new ArrayList<Configuration>(List.of(configuration, jenkinsCore));
        var provided = ArtifactMetadata.read(jenkinsCore).stream()
                .map(ProvidedArtifact::of)
                .collect(Collectors.toCollection(HashSet::new));
        if (!pluginRequests.isEmpty()) {
            var providerRoots = pluginRequests.stream()
                    .flatMap(request ->
                            requestsByDeclaration.get(request).stream().map(edge -> providerRoot(request, edge)))
                    .toList();
            var providers = providerGraph(providerRoots);
            var attributes = configuration.getAttributes();
            attributes.keySet().forEach(key -> copyAttribute(providers.getAttributes(), attributes, key));
            graphs.add(providers);
            var artifacts = ArtifactMetadata.read(providers);
            var providerRequests = DependencyRequests.resolved(providers);
            artifacts.stream()
                    .filter(metadata -> !DependencyRequests.pluginArchive(metadata, artifacts, providerRequests))
                    .map(ProvidedArtifact::of)
                    .forEach(provided::add);
            var pluginVariants = artifacts.stream()
                    .filter(metadata -> DependencyRequests.pluginArchive(metadata, artifacts, providerRequests))
                    .map(PluginComponent::of)
                    .collect(Collectors.toSet());
            var classRequests = providerRoots.stream()
                    .map(request -> {
                        var copy = request.copy();
                        if (copy instanceof ModuleDependency module) {
                            module.getArtifacts().clear();
                            if (module.getTargetConfiguration() != null) module.setTargetConfiguration(null);
                            if (module.getAttributes().keySet().contains(ARTIFACT_TYPE_ATTRIBUTE))
                                module.attributes(values -> values.attribute(
                                        ARTIFACT_TYPE_ATTRIBUTE,
                                        project.getObjects().named(ArtifactType.class, ArtifactType.PLUGIN_JAR)));
                        }
                        return copy;
                    })
                    .toList();
            var classes = providerGraph(classRequests);
            libraryAttributes(classes);
            // Archive and classes variants can use unrelated filenames and classifiers.
            ArtifactMetadata.read(classes).stream()
                    .filter(metadata -> pluginVariants.contains(PluginComponent.of(metadata)))
                    .map(ProvidedArtifact::of)
                    .forEach(provided::add);
        }
        var requests = ordinaryRequests.stream()
                .filter(request -> {
                    var artifacts = selectedArtifacts.get(request);
                    // Artifact-free project/aggregator roots can still supply transitive libraries.
                    return artifacts.isEmpty()
                            || artifacts.stream().anyMatch(metadata -> retainedJar(metadata, provided));
                })
                .toList();
        var libraries = resolutionGraph(requests);
        libraryAttributes(libraries);
        libraries.shouldResolveConsistentlyWith(configuration);
        graphs.add(libraries);
        var artifacts = ArtifactMetadata.read(libraries).stream()
                .filter(metadata -> retainedJar(metadata, provided))
                .toList();
        selection = new Selection(libraries, artifacts, List.copyOf(graphs));
        return selection;
    }

    private void libraryAttributes(Configuration libraries) {
        var attributes = libraries.getAttributes();
        attributes.attribute(Usage.USAGE_ATTRIBUTE, project.getObjects().named(Usage.class, Usage.JAVA_RUNTIME));
        attributes.attribute(Category.CATEGORY_ATTRIBUTE, project.getObjects().named(Category.class, Category.LIBRARY));
        attributes.attribute(
                ARTIFACT_TYPE_ATTRIBUTE, project.getObjects().named(ArtifactType.class, ArtifactType.PLUGIN_JAR));
    }

    private boolean retainedJar(ArtifactMetadata metadata, Set<ProvidedArtifact> provided) {
        return "jar".equals(metadata.artifact().getExtension()) && !provided.contains(ProvidedArtifact.of(metadata));
    }

    private record PluginComponent(Object component, Set<String> capabilities) {
        static PluginComponent of(ArtifactMetadata metadata) {
            return new PluginComponent(metadata.artifact().getId().getComponentIdentifier(), metadata.capabilities());
        }
    }

    private record ProvidedArtifact(Artifact artifact, Set<String> capabilities, Map<String, String> attributes) {
        static ProvidedArtifact of(ArtifactMetadata metadata) {
            var attributes = DependencyRequests.values(metadata.attributes());
            attributes
                    .keySet()
                    .removeIf(key -> key.equals("artifactType")
                            || key.equals("org.gradle.status")
                            || key.startsWith("org.jenkinsci.gradle.plugins.jpi2.plugin."));
            var capabilities = metadata.capabilities().stream()
                    .map(capability -> capability.substring(0, capability.lastIndexOf(':')))
                    .collect(Collectors.toSet());
            return new ProvidedArtifact(Artifact.of(metadata.artifact()), capabilities, Map.copyOf(attributes));
        }
    }

    private boolean selects(Dependency dependency, ResolvedArtifact artifact) {
        if (!(dependency instanceof ModuleDependency module)
                || module.getArtifacts().isEmpty()) return true;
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

    private boolean isLocalPlugin(ResolvedDependencyResult edge) {
        if (!(edge.getSelected().getId() instanceof ProjectComponentIdentifier local)) return false;
        var type = edge.getResolvedVariant().getAttributes().getAttribute(ARTIFACT_TYPE_ATTRIBUTE);
        if (type != null || !DependencyRequests.legacyPluginVariant(edge)) return false;
        var owner = (ProjectComponentIdentifier)
                configuration.getIncoming().getResolutionResult().getRoot().getId();
        if (!local.getBuild().equals(owner.getBuild())) return false;
        var candidate = project.getRootProject().findProject(local.getProjectPath());
        return candidate != null && candidate.getTasks().getNames().contains(V2JpiPlugin.JPI_TASK);
    }

    private synchronized Configuration resolutionTemplate() {
        if (resolutionTemplate == null) {
            configuration.getIncoming().getResolutionResult().getAllComponents();
            resolutionTemplate = configuration.copyRecursive();
            resolutionTemplate.getResolutionStrategy();
        }
        return resolutionTemplate;
    }

    private Dependency providerRoot(Dependency request, ResolvedDependencyResult edge) {
        var selected = edge.getSelected();
        ModuleDependency root;
        var owner = (ProjectComponentIdentifier)
                configuration.getIncoming().getResolutionResult().getRoot().getId();
        if (selected.getId() instanceof ProjectComponentIdentifier local
                && local.getBuild().equals(owner.getBuild())) {
            root = (ModuleDependency) project.getDependencies().project(Map.of("path", local.getProjectPath()));
        } else {
            var id = selected.getModuleVersion();
            root = (ModuleDependency)
                    project.getDependencies().create(id.getGroup() + ":" + id.getName() + ":" + id.getVersion());
            ((ExternalModuleDependency) root).version(version -> version.strictly(id.getVersion()));
        }
        if (request instanceof ModuleDependency original) {
            root.setTransitive(original.isTransitive());
            root.setTargetConfiguration(original.getTargetConfiguration());
            original.getExcludeRules().forEach(rule -> {
                var exclude = new HashMap<String, String>();
                if (rule.getGroup() != null) exclude.put("group", rule.getGroup());
                if (rule.getModule() != null) exclude.put("module", rule.getModule());
                root.exclude(exclude);
            });
            original.getAttributes()
                    .keySet()
                    .forEach(key -> copyAttribute(root.getAttributes(), original.getAttributes(), key));
            original.getRequestedCapabilities()
                    .forEach(capability -> root.capabilities(
                            handler -> handler.requireCapability(capability.getGroup() + ":" + capability.getName()
                                    + (capability.getVersion() == null ? "" : ":" + capability.getVersion()))));
            original.getArtifacts()
                    .forEach(artifact -> root.artifact(copy -> {
                        copy.setName(artifact.getName());
                        copy.setType(artifact.getType());
                        copy.setExtension(artifact.getExtension());
                        copy.setClassifier(artifact.getClassifier());
                        copy.setUrl(artifact.getUrl());
                    }));
        }
        return root;
    }

    private Configuration providerGraph(List<? extends Dependency> roots) {
        // Installed plugins supply their own graph, independent of consumer library upgrades.
        var graph = project.getConfigurations()
                .detachedConfiguration(roots.stream().map(Dependency::copy).toArray(Dependency[]::new));
        graph.setTransitive(configuration.isTransitive());
        configuration.getExcludeRules().forEach(rule -> {
            var exclude = new HashMap<String, String>();
            if (rule.getGroup() != null) exclude.put("group", rule.getGroup());
            if (rule.getModule() != null) exclude.put("module", rule.getModule());
            graph.exclude(exclude);
        });
        return graph;
    }

    private Configuration resolutionGraph(List<? extends Dependency> requests) {
        var graph = resolutionTemplate().copyRecursive(dependency -> false);
        requests.stream().map(Dependency::copy).forEach(graph.getDependencies()::add);
        return graph;
    }

    private static <T> void copyAttribute(AttributeContainer target, AttributeContainer source, Attribute<T> key) {
        target.attribute(key, source.getAttribute(key));
    }

    private record Selection(Configuration libraries, List<ArtifactMetadata> artifacts, List<Configuration> graphs) {}

    private record Artifact(String group, String module, String name, String classifier, String extension) {
        static Artifact of(ResolvedArtifact artifact) {
            var id = artifact.getModuleVersion().getId();
            return new Artifact(
                    id.getGroup(),
                    id.getName(),
                    artifact.getName(),
                    Objects.toString(artifact.getClassifier(), ""),
                    artifact.getExtension());
        }
    }
}
