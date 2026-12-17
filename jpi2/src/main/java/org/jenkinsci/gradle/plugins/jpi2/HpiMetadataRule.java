package org.jenkinsci.gradle.plugins.jpi2;

import java.util.Set;
import javax.inject.Inject;
import org.gradle.api.Action;
import org.gradle.api.artifacts.ComponentMetadataContext;
import org.gradle.api.artifacts.ComponentMetadataDetails;
import org.gradle.api.artifacts.ComponentMetadataRule;
import org.gradle.api.artifacts.VariantMetadata;
import org.gradle.api.artifacts.maven.PomModuleDescriptor;
import org.gradle.api.artifacts.result.ResolvedVariantResult;
import org.gradle.api.model.ObjectFactory;
import org.jetbrains.annotations.NotNull;

/**
 * Rule to make compile configurations use jar instead of hpi/jpi.
 */
abstract class HpiMetadataRule implements ComponentMetadataRule {

    /** Maven packaging types that identify Jenkins plugins. */
    public static final Set<String> PLUGIN_PACKAGINGS = Set.of("hpi", "jpi");
    /** Variant retaining the plugin archive for runtime use. */
    public static final String DEFAULT_RUNTIME_VARIANT = "defaultRuntime";

    /** Constructor used by Gradle's component metadata rule injection. */
    @Inject
    public HpiMetadataRule() {}

    /** @return the factory used to create artifact type attribute values */
    @Inject
    public abstract ObjectFactory getObjects();

    static boolean isPluginVariant(ResolvedVariantResult variant) {
        var type = variant.getAttributes().getAttribute(ArtifactType.ARTIFACT_TYPE_ATTRIBUTE);
        return type != null && ArtifactType.DEFAULT.equals(type.getName());
    }

    @Override
    public void execute(@NotNull ComponentMetadataContext componentMetadataContext) {
        PomModuleDescriptor pom = componentMetadataContext.getDescriptor(PomModuleDescriptor.class);
        if (pom == null) {
            return;
        }
        var details = componentMetadataContext.getDetails();
        if (PLUGIN_PACKAGINGS.contains(pom.getPackaging())) {
            details.withVariant(
                    "compile",
                    new DefaultSelectionAction(
                            details, "jar", getObjects().named(ArtifactType.class, ArtifactType.PLUGIN_JAR)));
            details.withVariant(
                    "runtime",
                    new DefaultSelectionAction(
                            details, "jar", getObjects().named(ArtifactType.class, ArtifactType.PLUGIN_JAR)));
            details.addVariant(
                    DEFAULT_RUNTIME_VARIANT,
                    "runtime",
                    new DefaultSelectionAction(
                            details, pom.getPackaging(), getObjects().named(ArtifactType.class, ArtifactType.DEFAULT)));
        }
    }

    private static class DefaultSelectionAction implements Action<VariantMetadata> {
        private final ComponentMetadataDetails details;
        private final String extension;
        private final ArtifactType artifactType;

        /** Creates an action that selects an artifact file and its Gradle artifact type. */
        public DefaultSelectionAction(ComponentMetadataDetails details, String extension, ArtifactType artifactType) {
            this.details = details;
            this.extension = extension;
            this.artifactType = artifactType;
        }

        @Override
        public void execute(@NotNull VariantMetadata variantMetadata) {
            variantMetadata.withFiles(files -> {
                files.removeAllFiles();
                files.addFile(details.getId().getName() + "-" + details.getId().getVersion() + "." + extension);
            });
            if (artifactType != null) {
                variantMetadata.getAttributes().attribute(ArtifactType.ARTIFACT_TYPE_ATTRIBUTE, artifactType);
            }
        }
    }
}
