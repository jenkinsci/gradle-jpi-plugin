package org.jenkinsci.gradle.plugins.jpi2;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.StandardOpenOption;
import java.util.jar.JarFile;
import java.util.jar.Manifest;
import org.jenkinsci.gradle.plugins.jpi.IntegrationTestHelper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

class RuntimeArtifactSelectionIntegrationTest extends V2IntegrationTestBase {
    @ParameterizedTest
    @CsvSource({
        "transitive,true",
        "excluded,true",
        "nontransitive,true",
        "configuration-excluded,true",
        "configuration-nontransitive,true",
        "substituted,false",
        "substituted-early,false",
        "substituted-late,false",
        "callback,false",
        "duplicate-excluded,false",
        "duplicate-nontransitive,false",
        "duplicate-reverse,false"
    })
    void respectsDeclaredProviderRequests(String mode, boolean bundled) throws Exception {
        var ith = fixture();
        MavenDependencyFixture.writeModule(tempDir.toPath(), "test.selection", "library", "jar", "");
        writePlugin("child", "library");
        writePlugin("provider", mode.equals("excluded") || mode.startsWith("configuration-") ? "child" : "library");
        MavenDependencyFixture.writeModule(
                tempDir.toPath(),
                "test.selection",
                "wrapper",
                "jar",
                MavenDependencyFixture.dependency("test.selection", "child"));
        var ordinary = "implementation(\"test.selection:provider:1\")\n";
        var excluded =
                "implementation(\"test.selection:provider:1\") { exclude(group = \"test.selection\", module = \"library\") }\n";
        var nontransitive = "implementation(\"test.selection:provider:1\") { isTransitive = false }\n";
        var requests = switch (mode) {
            case "transitive" -> "implementation(\"test.selection:wrapper:1\")\n";
            case "excluded" -> excluded;
            case "nontransitive" -> nontransitive;
            case "configuration-excluded", "configuration-nontransitive" -> ordinary;
            case "callback" -> "";
            case "substituted", "substituted-early", "substituted-late" ->
                "implementation(\"test.selection:alias:1\")\n";
            case "duplicate-excluded" -> excluded + ordinary;
            case "duplicate-nontransitive" -> nontransitive + ordinary;
            case "duplicate-reverse" -> ordinary + excluded;
            default -> throw new IllegalArgumentException(mode);
        };
        writeBuild(ith, requests + "implementation(\"test.selection:library:1\")");
        switch (mode) {
            case "configuration-excluded" -> appendBuild(ith, """
                    configurations.named("defaultRuntime") {
                        exclude(group = "test.selection", module = "child")
                    }
                    """);
            case "configuration-nontransitive" -> appendBuild(ith, """
                    configurations.named("defaultRuntime") { isTransitive = false }
                    """);
            case "substituted", "substituted-early" -> appendBuild(ith, """
                    configurations.all {
                        resolutionStrategy.dependencySubstitution {
                            substitute(module("test.selection:alias")).using(module("test.selection:provider:1"))
                        }
                    }
                    """);
        }
        if (mode.equals("substituted-late")) {
            appendBuild(ith, """
                    configurations.named("defaultRuntime") {
                        incoming.beforeResolve {
                            resolutionStrategy.dependencySubstitution {
                                substitute(module("test.selection:alias")).using(module("test.selection:provider:1"))
                            }
                        }
                    }
                    """);
        }
        if (mode.equals("callback")) {
            appendBuild(ith, """
                    configurations.named("defaultRuntime") {
                        withDependencies { add(project.dependencies.create("test.selection:provider:1")) }
                    }
                    """);
        }
        if (mode.equals("substituted-early")) {
            appendBuild(ith, """
                    configurations.getByName("defaultRuntime").incoming.resolutionResult.allComponents
                    """);
        }

        ith.gradleRunner().withArguments("jpi").build();

        try (var archive = archive(ith)) {
            assertThat(archive.getEntry("WEB-INF/lib/library-1.jar") != null).isEqualTo(bundled);
            assertThat(archive.getEntry("WEB-INF/lib/provider-1.jar")).isNull();
            if (mode.equals("transitive")) {
                assertThat(archive.getManifest().getMainAttributes().getValue("Plugin-Dependencies"))
                        .isNull();
                assertThat(archive.getEntry("WEB-INF/lib/child-1.jar")).isNotNull();
            }
        }
        assertThat(license(ith).contains("artifactId=\"library\"")).isEqualTo(bundled);
        if (mode.equals("transitive")) assertThat(license(ith)).contains("artifactId=\"child\"");
    }

    @ParameterizedTest
    @ValueSource(strings = {"alias", "provider"})
    void distinguishesVersionSpecificSubstitutions(String requested) throws Exception {
        var ith = fixture();
        MavenDependencyFixture.writeModule(tempDir.toPath(), "test.selection", "library", "jar", "");
        MavenDependencyFixture.writeModule(tempDir.toPath(), "test.selection", "provided", "jar", "");
        writePlugin("provider", "provided");
        writeBuild(ith, """
                implementation("test.selection:%s:1")
                implementation("test.selection:%s:2")
                """.formatted(requested, requested));
        appendBuild(ith, """
                configurations.all {
                    resolutionStrategy.dependencySubstitution {
                        substitute(module("test.selection:%s:1")).using(module("test.selection:provider:1"))
                        substitute(module("test.selection:%s:2")).using(module("test.selection:library:1"))
                    }
                }
                """.formatted(requested, requested));

        ith.gradleRunner().withArguments("jpi").build();

        try (var archive = archive(ith)) {
            assertThat(archive.getEntry("WEB-INF/lib/library-1.jar")).isNotNull();
            assertThat(archive.getEntry("WEB-INF/lib/provider-1.jar")).isNull();
            assertThat(archive.getEntry("WEB-INF/lib/provided-1.jar")).isNull();
        }
        assertThat(license(ith)).contains("artifactId=\"library\"").doesNotContain("artifactId=\"provided\"");
    }

    @ParameterizedTest
    @ValueSource(strings = {"jpi", "jar", "zip"})
    void includedPluginVariantProvidesLibrariesWithoutReadingItsArchiveForLicenses(String extension) throws Exception {
        var ith = fixture();
        MavenDependencyFixture.writeModule(tempDir.toPath(), "test.selection", "library", "jar", "");
        var provider = Files.createDirectories(tempDir.toPath().resolve("provider"));
        Files.writeString(ith.inProjectDir("settings.gradle.kts").toPath(), """
                rootProject.name = "test-plugin"
                includeBuild("provider")
                """);
        Files.writeString(provider.resolve("settings.gradle.kts"), "rootProject.name = \"provider\"");
        Files.writeString(provider.resolve("build.gradle.kts"), getBasePluginConfig() + """
                repositories { maven { url = uri("../repo") } }
                dependencies { implementation("test.selection:library:1") }
                tasks.jar { archiveClassifier.set("classes") }
                tasks.named<Zip>("jpi") { archiveExtension.set("%s") }
                val pluginType = org.jenkinsci.gradle.plugins.jpi2.ArtifactType.ARTIFACT_TYPE_ATTRIBUTE
                configurations.configureEach { attributes.attribute(pluginType, objects.named("pluginJar")) }
                configurations.create("jenkinsPluginElements") {
                    isCanBeResolved = false
                    isCanBeConsumed = true
                    extendsFrom(configurations.getByName("implementation"))
                    attributes.attribute(pluginType, objects.named("default"))
                    outgoing.artifact(tasks.named("jpi"))
                }
                """.formatted(extension));
        writeBuild(ith, """
                implementation("com.example:provider:1.0.0")
                implementation("test.selection:library:1")
                """);

        var metadata = ith.gradleRunner().withArguments("generateLicenseInfo").build();
        assertThat(metadata.task(":provider:jpi")).isNull();
        assertThat(license(ith)).doesNotContain("artifactId=\"library\"");
        var runner = ith.gradleRunner()
                .withArguments("jpi", "prepareServer", "prepareRun", "--configuration-cache", "--max-workers=2");
        runner.build();
        assertThat(runner.build().getOutput()).contains("Reusing configuration cache.");
        assertThat(ith.inProjectDir("work/plugins/provider.jpi")).exists();
        try (var archive = archive(ith)) {
            assertThat(archive.getEntry("WEB-INF/lib/library-1.jar")).isNull();
            assertThat(archive.getEntry("WEB-INF/lib/provider-1.0.0.jar")).isNull();
            assertThat(archive.getManifest().getMainAttributes().getValue("Plugin-Dependencies"))
                    .contains("provider:1.0.0");
        }
    }

    @Test
    void retainsSeparateClassifiedJarOfADeclaredPlugin() throws Exception {
        var ith = fixture();
        MavenDependencyFixture.writeModule(tempDir.toPath(), "test.selection", "library", "jar", "");
        writePlugin("provider", "library");
        var module = tempDir.toPath().resolve("repo/test/selection/provider/1");
        Files.copy(module.resolve("provider-1.jar"), module.resolve("provider-1-extra.jar"));
        writeBuild(ith, """
                implementation("test.selection:provider:1")
                implementation("test.selection:provider:1:extra@jar")
                """);

        ith.gradleRunner().withArguments("jpi", "prepareServer").build();
        assertThat(ith.inProjectDir("work/plugins/provider.jpi")).exists();
        assertThat(ith.inProjectDir("work/plugins/provider-extra.jpi")).doesNotExist();
        try (var archive = archive(ith)) {
            assertThat(archive.getEntry("WEB-INF/lib/provider-1-extra.jar")).isNotNull();
            assertThat(archive.getEntry("WEB-INF/lib/provider-1.jar")).isNull();
            assertThat(archive.getEntry("WEB-INF/lib/library-1.jar")).isNull();
        }
        assertThat(license(ith)).contains("artifactId=\"provider\"").doesNotContain("artifactId=\"library\"");
    }

    @Test
    void retainsDifferentArtifactNameFromAProvidedModule() throws Exception {
        var ith = fixture();
        MavenDependencyFixture.writeModule(tempDir.toPath(), "test.selection", "library", "jar", "");
        writePlugin("provider", "library");
        var module = tempDir.toPath().resolve("repo/test/selection/library/1");
        Files.copy(module.resolve("library-1.jar"), module.resolve("alternate-1.jar"));
        writeBuild(ith, """
                implementation("test.selection:provider:1")
                implementation("test.selection:library:1") { artifact { name = "alternate"; type = "jar" } }
                """);

        ith.gradleRunner().withArguments("jpi").build();
        try (var archive = archive(ith)) {
            assertThat(archive.getEntry("WEB-INF/lib/alternate-1.jar")).isNotNull();
            assertThat(archive.getEntry("WEB-INF/lib/library-1.jar")).isNull();
        }
        assertThat(license(ith)).contains("artifactId=\"library\"");
    }

    @Test
    void retainsClassifierRequestWithImplicitExtension() throws Exception {
        var ith = fixture();
        MavenDependencyFixture.writeModule(tempDir.toPath(), "test.selection", "library", "jar", "");
        var module = tempDir.toPath().resolve("repo/test/selection/library/1");
        Files.copy(module.resolve("library-1.jar"), module.resolve("library-1-extra.jar"));
        writeBuild(ith, """
                implementation("test.selection:library:1") {
                    artifact { classifier = "extra" }
                }
                """);

        ith.gradleRunner().withArguments("jpi").build();

        try (var archive = archive(ith)) {
            assertThat(archive.getEntry("WEB-INF/lib/library-1-extra.jar")).isNotNull();
        }
        assertThat(license(ith)).contains("artifactId=\"library\"");
    }

    @Test
    void retainsClassifiedOutgoingProjectJar() throws Exception {
        var ith = fixture();
        Files.writeString(ith.inProjectDir("settings.gradle.kts").toPath(), """
                rootProject.name = "test-plugin"
                include("library")
                """);
        var library = Files.createDirectories(tempDir.toPath().resolve("library"));
        Files.writeString(library.resolve("build.gradle.kts"), """
                plugins { `java-library` }
                group = "test.selection"
                version = "1"
                tasks.jar { archiveClassifier.set("linux") }
                """);
        writeBuild(ith, "implementation(project(\":library\"))");

        ith.gradleRunner().withArguments("jpi", "generateHpl").build();

        try (var archive = archive(ith)) {
            assertThat(archive.getEntry("WEB-INF/lib/library-1-linux.jar")).isNotNull();
        }
        try (var input = Files.newInputStream(
                ith.inProjectDir("build/hpl/test-plugin.hpl").toPath())) {
            assertThat(new Manifest(input).getMainAttributes().getValue("Libraries"))
                    .contains("library-1-linux.jar");
        }
    }

    @Test
    void retainsImplicitClassifiedModuleVariant() throws Exception {
        var ith = fixture();
        MavenDependencyFixture.writeModule(tempDir.toPath(), "test.selection", "library", "jar", "");
        var module = tempDir.toPath().resolve("repo/test/selection/library/1");
        Files.copy(module.resolve("library-1.jar"), module.resolve("library-1-linux.jar"));
        Files.writeString(module.resolve("library-1.module"), """
                {
                  "formatVersion": "1.1",
                  "component": {"group": "test.selection", "module": "library", "version": "1"},
                  "variants": [{
                    "name": "runtimeElements",
                    "attributes": {"org.gradle.category": "library", "org.gradle.usage": "java-runtime"},
                    "files": [{"name": "library-1-linux.jar", "url": "library-1-linux.jar"}]
                  }]
                }
                """);
        writeBuild(ith, "implementation(\"test.selection:library:1\")");
        appendBuild(ith, """
                repositories.withType<MavenArtifactRepository>().configureEach {
                    metadataSources { gradleMetadata(); mavenPom() }
                }
                """);

        ith.gradleRunner().withArguments("jpi").build();

        try (var archive = archive(ith)) {
            assertThat(archive.getEntry("WEB-INF/lib/library-1-linux.jar")).isNotNull();
        }
        assertThat(license(ith)).contains("artifactId=\"library\"");
    }

    @Test
    void siblingPluginProvidesLibrariesConsistentlyForPackagingAndLicenses() throws Exception {
        var ith = fixture();
        Files.writeString(ith.inProjectDir("settings.gradle.kts").toPath(), """
                rootProject.name = "test-plugin"
                include("provider")
                """);
        var provider = Files.createDirectories(tempDir.toPath().resolve("provider"));
        Files.writeString(provider.resolve("build.gradle.kts"), getBasePluginConfig() + """
                repositories { maven { url = uri("../repo") } }
                dependencies { implementation("test.selection:library:1") }
                """);
        MavenDependencyFixture.writeModule(tempDir.toPath(), "test.selection", "library", "jar", "");
        writeBuild(ith, """
                implementation(project(":provider"))
                implementation("test.selection:library:1")
                """);

        ith.gradleRunner().withArguments("jpi").build();

        try (var archive = archive(ith)) {
            assertThat(archive.getEntry("WEB-INF/lib/library-1.jar")).isNull();
        }
        assertThat(license(ith)).doesNotContain("artifactId=\"library\"");
    }

    @Test
    void unrelatedSiblingPluginDoesNotHideExternalLibraryLicense() throws Exception {
        var ith = fixture();
        Files.writeString(ith.inProjectDir("settings.gradle.kts").toPath(), """
                rootProject.name = "test-plugin"
                include("library")
                """);
        var library = Files.createDirectories(tempDir.toPath().resolve("library"));
        Files.writeString(library.resolve("build.gradle.kts"), getBasePluginConfig() + """
                group = "test.selection"
                version = "1"
                """);
        MavenDependencyFixture.writeModule(tempDir.toPath(), "test.selection", "library", "jar", "");
        writeBuild(ith, "implementation(\"test.selection:library:1\")");

        ith.gradleRunner().withArguments("jpi").build();

        try (var archive = archive(ith)) {
            assertThat(archive.getEntry("WEB-INF/lib/library-1.jar")).isNotNull();
        }
        assertThat(license(ith)).contains("artifactId=\"library\"");
    }

    private IntegrationTestHelper fixture() throws Exception {
        var ith = new IntegrationTestHelper(tempDir, "8.14");
        initBuild(ith);
        return ith;
    }

    private void writePlugin(String name, String child) throws Exception {
        MavenDependencyFixture.writeModule(
                tempDir.toPath(),
                "test.selection",
                name,
                "hpi",
                MavenDependencyFixture.dependency("test.selection", child));
        var module = tempDir.toPath().resolve("repo/test/selection/" + name + "/1");
        Files.copy(module.resolve(name + "-1.hpi"), module.resolve(name + "-1.jar"));
    }

    private void writeBuild(IntegrationTestHelper ith, String dependencies) throws Exception {
        Files.writeString(
                ith.inProjectDir("build.gradle.kts").toPath(), getBasePluginConfig() + """
                repositories {
                    exclusiveContent {
                        forRepository { maven { url = uri("repo") } }
                        filter { includeGroup("test.selection") }
                    }
                }
                dependencies {
                    %s
                }
                """.formatted(dependencies));
    }

    private JarFile archive(IntegrationTestHelper ith) throws Exception {
        return new JarFile(ith.inProjectDir("build/libs/test-plugin-1.0.0.jpi"));
    }

    private void appendBuild(IntegrationTestHelper ith, String script) throws Exception {
        Files.writeString(ith.inProjectDir("build.gradle.kts").toPath(), "\n" + script, StandardOpenOption.APPEND);
    }

    private String license(IntegrationTestHelper ith) throws Exception {
        return Files.readString(ith.inProjectDir("build/licenses/licenses.xml").toPath());
    }
}
