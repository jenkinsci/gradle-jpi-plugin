package org.jenkinsci.gradle.plugins.jpi2;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Collectors;
import org.gradle.api.artifacts.Configuration;
import org.gradle.api.artifacts.Dependency;
import org.gradle.api.artifacts.DependencyArtifact;
import org.gradle.api.artifacts.ExternalModuleDependency;
import org.gradle.api.artifacts.ModuleDependency;
import org.gradle.api.artifacts.ProjectDependency;
import org.gradle.api.artifacts.VersionConstraint;
import org.gradle.api.artifacts.component.ModuleComponentSelector;
import org.gradle.api.artifacts.component.ProjectComponentSelector;
import org.gradle.api.artifacts.result.ResolvedDependencyResult;
import org.gradle.api.attributes.AttributeContainer;

/** Correlates declared artifact selectors with resolved graph edges. */
final class DependencyRequests {
    private DependencyRequests() {}

    static Map<Dependency, List<ResolvedDependencyResult>> resolved(Configuration configuration) {
        return resolved(configuration, new ArrayList<>(configuration.getAllDependencies()));
    }

    static List<Dependency> split(Dependency request) {
        if (!(request instanceof ModuleDependency module)
                || module.getArtifacts().isEmpty()) return List.of(request);
        var plugins = module.getArtifacts().stream().anyMatch(DependencyRequests::pluginArtifact);
        var libraries = module.getArtifacts().stream().anyMatch(artifact -> !pluginArtifact(artifact));
        if (!plugins || !libraries) return List.of(request);
        var plugin = module.copy();
        plugin.getArtifacts().removeIf(artifact -> !pluginArtifact(artifact));
        var library = module.copy();
        library.getArtifacts().removeIf(DependencyRequests::pluginArtifact);
        return List.of(plugin, library);
    }

    private static boolean pluginArtifact(DependencyArtifact artifact) {
        return HpiMetadataRule.PLUGIN_PACKAGINGS.contains(
                artifact.getExtension() == null ? artifact.getType() : artifact.getExtension());
    }

    static Map<Dependency, List<ResolvedDependencyResult>> resolved(
            Configuration configuration, List<Dependency> declarations) {
        var edges = new HashMap<Request, List<ResolvedDependencyResult>>();
        for (var edge :
                configuration.getIncoming().getResolutionResult().getRoot().getDependencies()) {
            if (edge instanceof ResolvedDependencyResult resolved && !edge.isConstraint()) {
                var key = Request.of(resolved);
                if (key != null)
                    edges.computeIfAbsent(key, ignored -> new ArrayList<>()).add(resolved);
            }
        }
        var result = new LinkedHashMap<Dependency, List<ResolvedDependencyResult>>();
        for (var request : declarations) {
            var matches = edges.getOrDefault(Request.of(request), List.of()).stream()
                    .filter(edge -> matchesVariantRequest(request, edge))
                    .toList();
            if (request instanceof ModuleDependency module
                    && module.getTargetConfiguration() == null
                    && matches.size() > 1) {
                var explicitTargets = declarations.stream()
                        .filter(other -> Objects.equals(Request.of(other), Request.of(request)))
                        .filter(ModuleDependency.class::isInstance)
                        .map(ModuleDependency.class::cast)
                        .map(ModuleDependency::getTargetConfiguration)
                        .filter(Objects::nonNull)
                        .collect(Collectors.toSet());
                var implicit = matches.stream()
                        .filter(edge -> explicitTargets.stream().noneMatch(target -> namedVariant(edge, target)))
                        .toList();
                if (!implicit.isEmpty()) matches = implicit;
            }
            result.put(request, matches);
        }
        return result;
    }

    static boolean explicitLibrary(Dependency request) {
        return request instanceof ModuleDependency module
                && !module.getArtifacts().isEmpty()
                && module.getArtifacts().stream()
                        .noneMatch(artifact -> HpiMetadataRule.PLUGIN_PACKAGINGS.contains(
                                artifact.getExtension() == null ? artifact.getType() : artifact.getExtension()));
    }

    static boolean pluginRequest(Dependency request, ResolvedDependencyResult edge) {
        if (request instanceof ModuleDependency module && !module.getArtifacts().isEmpty()) {
            return !explicitLibrary(request);
        }
        return HpiMetadataRule.isPluginVariant(edge.getResolvedVariant());
    }

    static boolean legacyPluginVariant(ResolvedDependencyResult edge) {
        var name = edge.getResolvedVariant().getDisplayName();
        return name.equals("default")
                || name.equals("variant default")
                || name.equals("defaultRuntime")
                || name.equals("variant defaultRuntime");
    }

    static List<ResolvedDependencyResult> plugins(Configuration configuration) {
        return resolved(configuration).entrySet().stream()
                .flatMap(request -> request.getValue().stream().filter(edge -> pluginRequest(request.getKey(), edge)))
                .distinct()
                .toList();
    }

    static boolean pluginArchive(
            ArtifactMetadata metadata,
            List<ArtifactMetadata> artifacts,
            Map<Dependency, List<ResolvedDependencyResult>> requests) {
        if (HpiMetadataRule.PLUGIN_PACKAGINGS.contains(metadata.artifact().getExtension())) return true;
        var roots = requests.entrySet().stream()
                .filter(request -> request.getValue().stream()
                        .anyMatch(edge -> edge.getSelected()
                                        .getId()
                                        .equals(metadata.artifact().getId().getComponentIdentifier())
                                && metadata.matches(edge.getResolvedVariant())))
                .toList();
        if (!roots.isEmpty()
                && roots.stream()
                        .noneMatch(request -> request.getValue().stream()
                                .anyMatch(edge -> pluginRequest(request.getKey(), edge)
                                        && metadata.matches(edge.getResolvedVariant())))) return false;
        // Ad-hoc classifier selections can inherit an HPI module's plugin attributes.
        if (roots.isEmpty()
                && "jar".equals(metadata.artifact().getExtension())
                && metadata.artifact().getClassifier() != null
                && metadata.attributes().getAttribute(PluginVariantMetadata.ARCHIVE_NAME) == null) return false;
        return metadata.pluginArchive(artifacts);
    }

    private static boolean matchesVariantRequest(Dependency request, ResolvedDependencyResult edge) {
        if (!(request instanceof ModuleDependency module)) return true;
        if (module.getTargetConfiguration() != null && !namedVariant(edge, module.getTargetConfiguration()))
            return false;
        return values(module.getAttributes()).equals(values(edge.getRequested().getAttributes()))
                && module.getRequestedCapabilities().stream()
                        .map(capability -> capability.getGroup() + ":" + capability.getName())
                        .collect(Collectors.toSet())
                        .equals(edge.getRequested().getRequestedCapabilities().stream()
                                .map(capability -> capability.getGroup() + ":" + capability.getName())
                                .collect(Collectors.toSet()));
    }

    private static boolean namedVariant(ResolvedDependencyResult edge, String name) {
        var selected = edge.getResolvedVariant().getDisplayName();
        return selected.equals(name) || selected.equals("variant " + name);
    }

    static Map<String, String> values(AttributeContainer attributes) {
        var result = new HashMap<String, String>();
        attributes.keySet().stream()
                .forEach(key -> result.put(key.getName(), Objects.toString(attributes.getAttribute(key))));
        return result;
    }

    private record Request(String group, String name, List<Object> version) {
        static Request of(Dependency request) {
            if (request instanceof ProjectDependency local)
                return new Request(null, V2JpiPlugin.getProjectDependencyPath(local), List.of());
            if (request instanceof ExternalModuleDependency external)
                return new Request(request.getGroup(), request.getName(), version(external.getVersionConstraint()));
            return null;
        }

        static Request of(ResolvedDependencyResult edge) {
            if (edge.getRequested() instanceof ProjectComponentSelector local)
                return new Request(null, local.getProjectPath(), List.of());
            if (edge.getRequested() instanceof ModuleComponentSelector module)
                return new Request(module.getGroup(), module.getModule(), version(module.getVersionConstraint()));
            return null;
        }

        private static List<Object> version(VersionConstraint version) {
            return List.of(
                    version.getRequiredVersion(),
                    version.getPreferredVersion(),
                    version.getStrictVersion(),
                    version.getRejectedVersions(),
                    Objects.toString(version.getBranch(), ""));
        }
    }
}
