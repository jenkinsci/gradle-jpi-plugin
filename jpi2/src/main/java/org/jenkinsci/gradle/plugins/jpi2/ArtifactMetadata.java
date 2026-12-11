package org.jenkinsci.gradle.plugins.jpi2;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.gradle.api.GradleException;
import org.gradle.api.artifacts.Configuration;
import org.gradle.api.artifacts.ResolvedArtifact;
import org.gradle.api.artifacts.component.ModuleComponentIdentifier;
import org.gradle.api.artifacts.component.ProjectComponentIdentifier;
import org.gradle.api.artifacts.result.ResolvedVariantResult;
import org.gradle.api.attributes.AttributeContainer;
import org.gradle.api.capabilities.Capability;
import org.gradle.api.internal.artifacts.configurations.ArtifactCollectionInternal;
import org.gradle.api.internal.artifacts.ivyservice.resolveengine.artifact.ArtifactVisitor;
import org.gradle.api.internal.artifacts.ivyservice.resolveengine.artifact.LocalDependencyFiles;
import org.gradle.api.internal.artifacts.ivyservice.resolveengine.artifact.ResolvableArtifact;
import org.gradle.api.internal.file.FileCollectionStructureVisitor.VisitType;
import org.gradle.api.logging.Logging;
import org.gradle.internal.component.external.model.ImmutableCapabilities;
import org.gradle.internal.component.external.model.ModuleComponentArtifactIdentifier;
import org.gradle.internal.component.local.model.ComponentFileArtifactIdentifier;
import org.gradle.internal.component.local.model.LocalComponentArtifactMetadata;

/** Reads selected artifact identities without asking Gradle to fetch their files. */
record ArtifactMetadata(
        ResolvedArtifact artifact,
        AttributeContainer attributes,
        Set<String> capabilities,
        String fileName,
        Object producer) {
    private static final Method MODULE_FILE_NAME = moduleFileNameMethod();
    private static final Method CAPABILITY_SET = capabilitySetMethod();

    private static Method capabilitySetMethod() {
        try {
            return ImmutableCapabilities.class.getMethod("asSet");
        } catch (NoSuchMethodException missing) {
            throw new ExceptionInInitializerError(missing);
        }
    }

    private static Set<String> capabilityKeys(Iterable<?> values) {
        var keys = new HashSet<String>();
        for (var value : values) {
            var capability = (Capability) value;
            keys.add(capability.getGroup() + ":" + capability.getName() + ":"
                    + Objects.toString(capability.getVersion(), ""));
        }
        return Set.copyOf(keys);
    }

    private static Map<String, String> variantAttributes(AttributeContainer attributes) {
        var values = DependencyRequests.values(attributes);
        // Artifact views add an extension attribute absent from the selected graph variant.
        values.remove("artifactType");
        return values;
    }

    boolean matches(ResolvedVariantResult variant) {
        var actual = variantAttributes(attributes);
        return capabilities.equals(capabilityKeys(variant.getCapabilities()))
                && variantAttributes(variant.getAttributes()).entrySet().stream()
                        .allMatch(entry -> Objects.equals(actual.get(entry.getKey()), entry.getValue()));
    }

    private boolean sameVariant(ArtifactMetadata other) {
        return artifact.getId()
                        .getComponentIdentifier()
                        .equals(other.artifact().getId().getComponentIdentifier())
                && capabilities.equals(other.capabilities())
                && variantAttributes(attributes).equals(variantAttributes(other.attributes()));
    }

    private static Method moduleFileNameMethod() {
        // Gradle 10 renamed this metadata accessor; both names avoid resolving files.
        try {
            return ModuleComponentArtifactIdentifier.class.getMethod("getDestinationFileName");
        } catch (NoSuchMethodException renamed) {
            try {
                return ModuleComponentArtifactIdentifier.class.getMethod("getFileName");
            } catch (NoSuchMethodException missing) {
                throw new ExceptionInInitializerError(missing);
            }
        }
    }

    static List<ArtifactMetadata> read(Configuration configuration) {
        var artifacts = new ArrayList<ArtifactMetadata>();
        var failures = new ArrayList<Throwable>();
        // ArtifactVisitor gained a source-variant argument in Gradle 9. Adapt that one
        // signature at the boundary; the public artifact collector always requires files.
        var visitor = (ArtifactVisitor) Proxy.newProxyInstance(
                ArtifactVisitor.class.getClassLoader(),
                new Class<?>[] {ArtifactVisitor.class},
                (proxy, method, args) -> {
                    return switch (method.getName()) {
                        case "requireArtifactFiles" -> false;
                        // Visiting a generated file tree would snapshot task outputs during
                        // configuration, even when no artifact files are requested.
                        case "prepareForVisit" ->
                            args[0] instanceof LocalDependencyFiles ? VisitType.NoContents : VisitType.Visit;
                        case "visitArtifact" -> {
                            var artifact = (ResolvableArtifact) args[args.length - 1];
                            // File dependencies have no module metadata or public artifact view.
                            var component = artifact.getId().getComponentIdentifier();
                            if (!(component instanceof ModuleComponentIdentifier)
                                    && !(component instanceof ProjectComponentIdentifier)) yield null;
                            var attributes = Arrays.stream(args)
                                    .filter(AttributeContainer.class::isInstance)
                                    .map(AttributeContainer.class::cast)
                                    .findFirst()
                                    .orElseThrow();
                            var capabilities = Arrays.stream(args)
                                    .filter(ImmutableCapabilities.class::isInstance)
                                    .findFirst()
                                    .orElseThrow();
                            artifacts.add(new ArtifactMetadata(
                                    artifact.toPublicView(),
                                    attributes,
                                    capabilityKeys((Iterable<?>) CAPABILITY_SET.invoke(capabilities)),
                                    fileName(artifact),
                                    artifact));
                            yield null;
                        }
                        case "visitFailure" -> {
                            failures.add((Throwable) args[0]);
                            yield null;
                        }
                        case "endVisitCollection" -> null;
                        case "toString" -> "Jenkins artifact metadata visitor";
                        case "hashCode" -> System.identityHashCode(proxy);
                        case "equals" -> proxy == args[0];
                        default -> InvocationHandler.invokeDefault(proxy, method, args);
                    };
                });
        var collection = (ArtifactCollectionInternal) configuration
                .getIncoming()
                .artifactView(view -> view.setLenient(true))
                .getArtifacts();
        collection.visitArtifacts(visitor);
        failures.forEach(failure -> Logging.getLogger(ArtifactMetadata.class)
                .warn("Artifact metadata is incomplete: {}", failure.getMessage()));
        return List.copyOf(artifacts);
    }

    private static String fileName(ResolvableArtifact artifact) {
        var id = artifact.getId();
        if (id instanceof ModuleComponentArtifactIdentifier module) {
            try {
                return (String) MODULE_FILE_NAME.invoke(module);
            } catch (ReflectiveOperationException failure) {
                throw new GradleException("Cannot inspect artifact filename: " + module, failure);
            }
        }
        if (id instanceof ComponentFileArtifactIdentifier file) return file.getFileName();
        if (id instanceof LocalComponentArtifactMetadata local)
            return local.getFile().getName();
        return artifact.getArtifactName().getDisplayName();
    }

    boolean pluginVariant() {
        var type = attributes.getAttribute(ArtifactType.ARTIFACT_TYPE_ATTRIBUTE);
        return type != null && ArtifactType.DEFAULT.equals(type.getName());
    }

    boolean pluginArchive(List<ArtifactMetadata> artifacts) {
        if (HpiMetadataRule.PLUGIN_PACKAGINGS.contains(artifact.getExtension())) return true;
        if (!pluginVariant()) return false;
        var declared = attributes.getAttribute(PluginVariantMetadata.ARCHIVE_NAME);
        if (declared != null && !declared.isEmpty()) return declared.equals(fileName);
        var candidates = artifacts.stream()
                .filter(ArtifactMetadata::pluginVariant)
                .filter(this::sameVariant)
                .toList();
        if (candidates.stream()
                .anyMatch(candidate -> HpiMetadataRule.PLUGIN_PACKAGINGS.contains(
                        candidate.artifact().getExtension()))) return false;
        if (candidates.size() == 1) return true;
        throw new GradleException("Plugin variant has multiple artifacts without archive metadata: "
                + artifact.getId().getComponentIdentifier());
    }
}
