package org.jenkinsci.gradle.plugins.jpi2;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;
import java.util.jar.JarFile;
import java.util.jar.Manifest;
import org.jenkinsci.gradle.plugins.jpi.IntegrationTestHelper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

class RuntimeArtifactSelectionIntegrationTest extends V2IntegrationTestBase {
    @Test
    void excludesADeclaredPluginsClassesReachedThroughALibrary() throws Exception {
        var ith = fixture();
        MavenDependencyFixture.writeModule(tempDir.toPath(), "test.selection", "library", "jar", "");
        writePlugin("provider", "library");
        MavenDependencyFixture.writeModule(
                tempDir.toPath(),
                "test.selection",
                "wrapper",
                "jar",
                MavenDependencyFixture.dependency("test.selection", "provider"));
        writeBuild(ith, """
                implementation("test.selection:provider:1")
                implementation("test.selection:wrapper:1")
                """);

        ith.gradleRunner().withArguments("jpi").build();

        try (var archive = archive(ith)) {
            assertThat(archive.getEntry("WEB-INF/lib/wrapper-1.jar")).isNotNull();
            assertThat(archive.getEntry("WEB-INF/lib/provider-1.jar")).isNull();
            assertThat(archive.getEntry("WEB-INF/lib/library-1.jar")).isNull();
        }
        assertThat(license(ith))
                .contains("artifactId=\"wrapper\"")
                .doesNotContain("artifactId=\"provider\"", "artifactId=\"library\"");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void standardIncludedPluginPublishesItsIdentityAndOwnClasses(boolean customArchive) throws Exception {
        var ith = fixture();
        var root = tempDir.toPath();
        Files.writeString(root.resolve("settings.gradle.kts"), """
                rootProject.name = "test-plugin"
                includeBuild("provider")
                """);
        var producer = Files.createDirectories(root.resolve("provider"));
        Files.writeString(producer.resolve("settings.gradle.kts"), "rootProject.name = \"provider\"");
        Files.writeString(
                producer.resolve("build.gradle.kts"),
                getBasePluginConfig()
                        + """
                jenkinsPlugin {
                    pluginId.set("actual-provider")
                    versionSource.set(org.jenkinsci.gradle.plugins.jpi2.VersionSource.FIXED)
                    fixedVersion.set("2.0-beta")
                }
                %s
                """.formatted(
                                        customArchive
                                                ? "tasks.named<Zip>(\"jpi\") { archiveFileName.set(\"custom-dist.jpi\") }"
                                                : ""));
        MavenDependencyFixture.writeModule(
                root,
                "test.selection",
                "wrapper",
                "jar",
                MavenDependencyFixture.dependency("com.example", "provider")
                        .replace("<version>1</version>", "<version>1.0.0</version>"));
        writeBuild(ith, """
                implementation("com.example:provider:1.0.0")
                implementation("test.selection:wrapper:1")
                """);

        var metadata = ith.gradleRunner().withArguments("generateLicenseInfo").build();
        assertThat(metadata.task(":provider:jpi")).isNull();
        var runner = ith.gradleRunner().withArguments("prepareServer", "--configuration-cache");
        runner.build();
        assertThat(runner.build().getOutput()).contains("Reusing configuration cache");
        assertThat(ith.inProjectDir("work/plugins").list())
                .containsExactlyInAnyOrder("test-plugin.jpi", "actual-provider.jpi");
        try (var archive = archive(ith)) {
            assertThat(archive.getManifest().getMainAttributes().getValue("Plugin-Dependencies"))
                    .isEqualTo("actual-provider:2.0-beta");
            assertThat(archive.getEntry("WEB-INF/lib/provider-1.0.0.jar")).isNull();
            assertThat(archive.getEntry("WEB-INF/lib/wrapper-1.jar")).isNotNull();
        }
    }

    @Test
    void retainsAnExplicitProjectConfigurationAlongsideThePluginRequest() throws Exception {
        var ith = fixture();
        var root = tempDir.toPath();
        Files.writeString(
                root.resolve("settings.gradle.kts"), "rootProject.name = \"test-plugin\"\ninclude(\"provider\")");
        var producer = Files.createDirectories(root.resolve("provider"));
        Files.writeString(producer.resolve("build.gradle.kts"), getBasePluginConfig() + """
                repositories { maven { url = uri("../repo") } }
                val extrasJar = tasks.register<Jar>("extrasJar") { archiveClassifier.set("extra") }
                configurations.create("extras") {
                    isCanBeResolved = false
                    outgoing.artifact(extrasJar)
                }
                dependencies { add("extras", "test.selection:library:1") }
                """);
        MavenDependencyFixture.writeModule(root, "test.selection", "library", "jar", "");
        writeBuild(ith, """
                runtimeOnly(project(":provider"))
                runtimeOnly(project(mapOf("path" to ":provider", "configuration" to "extras")))
                """);

        ith.gradleRunner().withArguments("jpi").build();
        try (var archive = archive(ith)) {
            assertThat(archive.getEntry("WEB-INF/lib/provider-1.0.0-extra.jar")).isNotNull();
            assertThat(archive.getEntry("WEB-INF/lib/library-1.jar")).isNotNull();
        }
        assertThat(license(ith)).contains("artifactId=\"library\"");
    }

    @Test
    void splitsMixedPluginAndLibraryArtifactsOfOneDeclaration() throws Exception {
        var ith = fixture();
        MavenDependencyFixture.writeModule(tempDir.toPath(), "test.selection", "library", "jar", "");
        writePlugin("provider", "library");
        var module = tempDir.toPath().resolve("repo/test/selection/provider/1");
        Files.copy(module.resolve("provider-1.jar"), module.resolve("provider-1-extra.jar"));
        writeBuild(ith, """
                implementation("test.selection:provider:1") {
                    artifact { type = "hpi"; extension = "hpi" }
                    artifact { type = "jar"; extension = "jar"; classifier = "extra" }
                }
                implementation("test.selection:library:1")
                """);

        ith.gradleRunner().withArguments("jpi", "prepareServer").build();
        try (var archive = archive(ith)) {
            assertThat(archive.getEntry("WEB-INF/lib/provider-1-extra.jar")).isNotNull();
            assertThat(archive.getEntry("WEB-INF/lib/library-1.jar")).isNull();
        }
        assertThat(license(ith)).contains("artifactId=\"provider\"").doesNotContain("artifactId=\"library\"");
    }

    @Test
    void retainsAnotherCapabilityWithIdenticalArtifactCoordinates() throws Exception {
        var ith = fixture();
        var root = tempDir.toPath();
        MavenDependencyFixture.writeModule(root, "test.selection", "library", "jar", "");
        writePlugin("provider", "library");
        var module = root.resolve("repo/test/selection/library/1");
        for (var kind : List.of("main", "extra")) {
            Files.createDirectories(module.resolve(kind));
            Files.copy(module.resolve("library-1.jar"), module.resolve(kind + "/library-1.jar"));
        }
        Files.writeString(module.resolve("library-1.module"), """
                {"formatVersion":"1.1", "component":{"group":"test.selection","module":"library","version":"1"},
                 "variants":[
                   {"name":"main","attributes":{"org.gradle.usage":"java-runtime"},
                    "files":[{"name":"library-1.jar","url":"main/library-1.jar"}]},
                   {"name":"extra","attributes":{"org.gradle.usage":"java-runtime"},
                    "capabilities":[{"group":"test.selection","name":"library-extra","version":"1"}],
                    "files":[{"name":"library-1.jar","url":"extra/library-1.jar"}]}
                 ]}
                """);
        writeBuild(ith, """
                implementation("test.selection:provider:1")
                implementation("test.selection:library:1") { capabilities { requireCapability("test.selection:library-extra") } }
                """);
        appendBuild(ith, """
                repositories.withType<MavenArtifactRepository>().configureEach {
                    metadataSources { gradleMetadata(); mavenPom() }
                }
                """);

        ith.gradleRunner().withArguments("jpi").build();
        try (var archive = archive(ith)) {
            assertThat(archive.getEntry("WEB-INF/lib/library-1.jar")).isNotNull();
        }
        assertThat(license(ith)).contains("artifactId=\"library\"");
    }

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
    @ValueSource(strings = {"jpi", "jar", "zip", "late-zip"})
    void includedPluginVariantProvidesLibrariesWithoutReadingItsArchiveForLicenses(String extension) throws Exception {
        var ith = fixture();
        MavenDependencyFixture.writeModule(tempDir.toPath(), "test.selection", "library", "jar", "");
        var provider = Files.createDirectories(tempDir.toPath().resolve("provider"));
        Files.writeString(ith.inProjectDir("settings.gradle.kts").toPath(), """
                rootProject.name = "test-plugin"
                includeBuild("provider")
                """);
        Files.writeString(provider.resolve("settings.gradle.kts"), "rootProject.name = \"provider\"");
        Files.writeString(
                provider.resolve("build.gradle.kts"),
                getBasePluginConfig()
                        + """
                repositories { maven { url = uri("../repo") } }
                dependencies { implementation("test.selection:library:1") }
                jenkinsPlugin {
                    pluginId.set("actual-provider")
                    versionSource.set(org.jenkinsci.gradle.plugins.jpi2.VersionSource.FIXED)
                    fixedVersion.set("2.0-beta")
                }
                tasks.jar { archiveClassifier.set("classes") }
                tasks.named<Zip>("jpi") { archiveExtension.set("%s") }
                val pluginType = org.jenkinsci.gradle.plugins.jpi2.ArtifactType.ARTIFACT_TYPE_ATTRIBUTE
                configurations.configureEach { attributes.attribute(pluginType, objects.named("pluginJar")) }
                configurations.create("jenkinsPluginElements") {
                    isCanBeResolved = false
                    isCanBeConsumed = true
                    extendsFrom(configurations.getByName("implementation"))
                    attributes.attribute(pluginType, objects.named("default"))
                    %s
                }
                """.formatted(
                                        extension.equals("late-zip") ? "zip" : extension,
                                        extension.equals("late-zip")
                                                ? ""
                                                : "outgoing.artifact(tasks.named(\"jpi\")); outgoing.artifact(tasks.named(\"jar\"))")
                        + (extension.equals("late-zip")
                                ? "\nafterEvaluate { configurations.getByName(\"jenkinsPluginElements\").outgoing.artifact(tasks.named(\"jpi\")); configurations.getByName(\"jenkinsPluginElements\").outgoing.artifact(tasks.named(\"jar\")) }\n"
                                : ""));
        writeBuild(ith, """
                implementation("com.example:provider:1.0.0")
                implementation("test.selection:library:1")
                """);

        var metadata = ith.gradleRunner().withArguments("generateLicenseInfo").build();
        assertThat(metadata.task(":provider:jpi")).isNull();
        assertThat(license(ith)).doesNotContain("artifactId=\"library\"");
        var runner =
                ith.gradleRunner().withArguments("jpi", "prepareServer", "--configuration-cache", "--max-workers=2");
        runner.build();
        assertThat(runner.build().getOutput()).contains("Reusing configuration cache.");
        assertThat(ith.inProjectDir("work/plugins").list())
                .containsExactlyInAnyOrder("test-plugin.jpi", "actual-provider.jpi");
        runner.withArguments("prepareRun", "--configuration-cache", "--max-workers=2");
        runner.build();
        assertThat(runner.build().getOutput()).contains("Reusing configuration cache.");
        assertThat(ith.inProjectDir("work/plugins").list())
                .containsExactlyInAnyOrder("test-plugin.hpl", "actual-provider.jpi");
        try (var archive = archive(ith)) {
            assertThat(archive.getEntry("WEB-INF/lib/library-1.jar")).isNull();
            assertThat(archive.getEntry("WEB-INF/lib/provider-1.0.0.jar")).isNull();
            assertThat(archive.getManifest().getMainAttributes().getValue("Plugin-Dependencies"))
                    .contains("actual-provider:2.0-beta");
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"bundled", "provided"})
    void licensesRemainAvailableWhenLibraryJarIsMissing(String mode) throws Exception {
        var ith = fixture();
        MavenDependencyFixture.writeModule(tempDir.toPath(), "test.selection", "library", "jar", "");
        Files.delete(tempDir.toPath().resolve("repo/test/selection/library/1/library-1.jar"));
        writePlugin("provider", "library");
        writeBuild(
                ith,
                mode.equals("provided")
                        ? "implementation(\"test.selection:provider:1\")\nimplementation(\"test.selection:library:1\")"
                        : "implementation(\"test.selection:library:1\")");
        ith.gradleRunner().withArguments("generateLicenseInfo").build();
        assertThat(license(ith).contains("artifactId=\"library\"")).isEqualTo(mode.equals("bundled"));
        if (mode.equals("bundled")) {
            assertThat(ith.gradleRunner().withArguments("jpi").buildAndFail().getOutput())
                    .contains("library-1.jar");
        }
    }

    @Test
    void excludesAClassifiedJarBundledByAnotherPlugin() throws Exception {
        var ith = fixture();
        MavenDependencyFixture.writeModule(tempDir.toPath(), "test.selection", "library", "jar", "");
        writePlugin("child", "library");
        writePlugin("provider", "child");
        var child = tempDir.toPath().resolve("repo/test/selection/child/1");
        Files.copy(child.resolve("child-1.jar"), child.resolve("child-1-extra.jar"));
        var pom = tempDir.toPath().resolve("repo/test/selection/provider/1/provider-1.pom");
        Files.writeString(pom, Files.readString(pom).replace("</dependencies>", """
                <dependency><groupId>test.selection</groupId><artifactId>child</artifactId>
                <version>1</version><classifier>extra</classifier></dependency></dependencies>
                """));
        writeBuild(ith, """
                implementation("test.selection:provider:1")
                implementation("test.selection:child:1:extra@jar")
                """);
        ith.gradleRunner().withArguments("jpi").build();
        try (var archive = archive(ith)) {
            assertThat(archive.getEntry("WEB-INF/lib/child-1-extra.jar")).isNull();
        }
        assertThat(license(ith)).doesNotContain("artifactId=\"child\"");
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
    void retainsLibraryVariantOfAPluginSelectedThroughAnotherCapability() throws Exception {
        var ith = fixture();
        writePlugin("provider", "unused");
        var module = tempDir.toPath().resolve("repo/test/selection/provider/1");
        Files.copy(module.resolve("provider-1.jar"), module.resolve("provider-1-extra.jar"));
        Files.writeString(module.resolve("provider-1.module"), """
                {
                  "formatVersion": "1.1",
                  "component": {"group": "test.selection", "module": "provider", "version": "1"},
                  "variants": [{
                    "name": "plugin",
                    "attributes": {"org.gradle.category": "library", "org.gradle.usage": "java-runtime",
                      "org.jenkinsci.gradle.plugins.jpi2.artifact.type": "default"},
                    "files": [{"name": "provider-1.hpi", "url": "provider-1.hpi"}]
                  }, {
                    "name": "library",
                    "attributes": {"org.gradle.category": "library", "org.gradle.usage": "java-runtime"},
                    "capabilities": [{"group": "test.selection", "name": "provider-extra", "version": "1"}],
                    "files": [{"name": "provider-1-extra.jar", "url": "provider-1-extra.jar"}]
                  }]
                }
                """);
        writeBuild(ith, """
                implementation("test.selection:provider:1")
                implementation("test.selection:provider:1") {
                    capabilities { requireCapability("test.selection:provider-extra") }
                }
                """);
        appendBuild(ith, """
                repositories.withType<MavenArtifactRepository>().configureEach {
                    metadataSources { gradleMetadata(); mavenPom() }
                }
                """);

        ith.gradleRunner().withArguments("jpi", "prepareServer").build();

        try (var archive = archive(ith)) {
            assertThat(archive.getEntry("WEB-INF/lib/provider-1-extra.jar")).isNotNull();
            assertThat(archive.getManifest().getMainAttributes().getValue("Plugin-Dependencies"))
                    .isEqualTo("provider:1");
        }
        assertThat(ith.inProjectDir("work/plugins/provider.jpi")).exists();
        assertThat(license(ith)).contains("artifactId=\"provider\"");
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
                jenkinsPlugin {
                    pluginId.set("actual-provider")
                    versionSource.set(org.jenkinsci.gradle.plugins.jpi2.VersionSource.FIXED)
                    fixedVersion.set("2.0-beta")
                }
                """);
        MavenDependencyFixture.writeModule(tempDir.toPath(), "test.selection", "library", "jar", "");
        writeBuild(ith, """
                implementation(project(":provider"))
                implementation("test.selection:library:1")
                """);

        ith.gradleRunner().withArguments("jpi").build();

        try (var archive = archive(ith)) {
            assertThat(archive.getEntry("WEB-INF/lib/library-1.jar")).isNull();
            assertThat(archive.getManifest().getMainAttributes().getValue("Plugin-Dependencies"))
                    .isEqualTo("actual-provider:2.0-beta");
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

    @Test
    void classifiedPluginJarAloneIsOnlyALibrary() throws Exception {
        var ith = fixture();
        MavenDependencyFixture.writeModule(tempDir.toPath(), "test.selection", "library", "jar", "");
        writePlugin("provider", "library");
        var module = tempDir.toPath().resolve("repo/test/selection/provider/1");
        Files.copy(module.resolve("provider-1.jar"), module.resolve("provider-1-extra.jar"));
        writeBuild(ith, "implementation(\"test.selection:provider:1:extra@jar\")");

        ith.gradleRunner().withArguments("jpi", "prepareServer").build();

        try (var archive = archive(ith)) {
            assertThat(archive.getEntry("WEB-INF/lib/provider-1-extra.jar")).isNotNull();
            assertThat(archive.getManifest().getMainAttributes().getValue("Plugin-Dependencies"))
                    .isNull();
        }
        assertThat(ith.inProjectDir("work/plugins").list()).containsExactly("test-plugin.jpi");
    }

    @ParameterizedTest
    @ValueSource(strings = {"hpi", "jpi"})
    void explicitPluginArchiveProvidesItsTransitiveLibraries(String extension) throws Exception {
        var ith = fixture();
        MavenDependencyFixture.writeModule(tempDir.toPath(), "test.selection", "library", "jar", "");
        writePlugin("provider", "library");
        var module = tempDir.toPath().resolve("repo/test/selection/provider/1");
        if (extension.equals("jpi")) Files.copy(module.resolve("provider-1.hpi"), module.resolve("provider-1.jpi"));
        writeBuild(ith, """
                implementation("test.selection:provider:1@%s") { isTransitive = true }
                implementation("test.selection:library:1")
                """.formatted(extension));

        ith.gradleRunner().withArguments("jpi", "prepareServer").build();

        try (var archive = archive(ith)) {
            assertThat(archive.getEntry("WEB-INF/lib/library-1.jar")).isNull();
            assertThat(archive.getManifest().getMainAttributes().getValue("Plugin-Dependencies"))
                    .isEqualTo("provider:1");
        }
        assertThat(license(ith)).doesNotContain("artifactId=\"library\"");
    }

    @Test
    void explicitSiblingLibraryVariantRetainsItsJarAndLibraries() throws Exception {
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
                implementation(project(mapOf("path" to ":provider", "configuration" to "runtimeElements")))
                """);

        ith.gradleRunner().withArguments("jpi").build();

        try (var archive = archive(ith)) {
            assertThat(archive.getEntry("WEB-INF/lib/provider-1.0.0.jar")).isNotNull();
            assertThat(archive.getEntry("WEB-INF/lib/library-1.jar")).isNotNull();
            assertThat(archive.getManifest().getMainAttributes().getValue("Plugin-Dependencies"))
                    .isNull();
        }
        assertThat(license(ith)).contains("artifactId=\"library\"");
    }

    @Test
    void plainJavaResolutionDoesNotReadPluginIdentityOrRealizeJpi() throws Exception {
        var ith = fixture();
        Files.writeString(ith.inProjectDir("settings.gradle.kts").toPath(), """
                rootProject.name = "test-plugin"
                include("provider")
                """);
        Files.writeString(ith.inProjectDir("build.gradle.kts").toPath(), """
                plugins { `java-library` }
                dependencies { implementation(project(":provider")) }
                val compile = configurations.getByName("compileClasspath")
                tasks.register("resolveJava") {
                    doLast { println(compile.incoming.artifacts.artifactFiles.files) }
                }
                """);
        var provider = Files.createDirectories(tempDir.toPath().resolve("provider"));
        Files.writeString(provider.resolve("build.gradle.kts"), getBasePluginConfig() + """
                jenkinsPlugin {
                    versionSource.set(org.jenkinsci.gradle.plugins.jpi2.VersionSource.GIT)
                    gitVersion { allowDirty.set(false) }
                }
                tasks.named("jpi") { throw GradleException("JPI task must remain lazy") }
                """);
        var root = tempDir.toPath();
        Files.writeString(root.resolve("dirty.txt"), "before");
        GitVersion.runGit(root, "init");
        GitVersion.runGit(root, "add", ".");
        GitVersion.runGit(
                root,
                "-c",
                "user.name=Tests",
                "-c",
                "user.email=tests@example.invalid",
                "-c",
                "commit.gpgSign=false",
                "commit",
                "-m",
                "Initial commit");
        Files.writeString(root.resolve("dirty.txt"), "after");

        ith.gradleRunner()
                .withArguments("resolveJava", "--no-configuration-cache")
                .build();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void stagesDistinctPluginIdentitiesWithIdenticalArchiveNames(boolean sameComponent) throws Exception {
        var ith = fixture();
        var root = tempDir.toPath();
        if (sameComponent) {
            Files.writeString(root.resolve("settings.gradle.kts"), """
                    rootProject.name = "test-plugin"
                    includeBuild("provider")
                    """);
            writeZipProducer(root.resolve("provider"), "provider", true);
            writeBuild(ith, """
                    runtimeOnly("com.example:provider:1.0.0")
                    runtimeOnly("com.example:provider:1.0.0") {
                        capabilities { requireCapability("com.example:provider-beta") }
                    }
                    """);
        } else {
            Files.writeString(root.resolve("settings.gradle.kts"), """
                    rootProject.name = "test-plugin"
                    includeBuild("alpha")
                    includeBuild("beta")
                    """);
            writeZipProducer(root.resolve("alpha"), "alpha", false);
            writeZipProducer(root.resolve("beta"), "beta", false);
            writeBuild(ith, """
                    runtimeOnly("com.example:alpha:1.0.0")
                    runtimeOnly("com.example:beta:1.0.0")
                    """);
        }

        var runner = ith.gradleRunner().withArguments("prepareServer", "--configuration-cache", "--max-workers=2");
        runner.build();
        assertThat(runner.build().getOutput()).contains("Reusing configuration cache");

        assertThat(ith.inProjectDir("work/plugins").list())
                .containsExactlyInAnyOrder("test-plugin.jpi", "alpha.jpi", "beta.jpi");
        try (var archive = archive(ith)) {
            assertThat(archive.getManifest()
                            .getMainAttributes()
                            .getValue("Plugin-Dependencies")
                            .split(","))
                    .containsExactlyInAnyOrder("alpha:1.0-alpha", "beta:1.0-beta");
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"conflict", "force", "constraint", "substitution"})
    void consumerLibraryUpgradesDoNotChangeTheInstalledPluginsSuppliedGraph(String mode) throws Exception {
        var ith = fixture();
        var root = tempDir.toPath();
        MavenDependencyFixture.writeModule(root, "test.selection", "added", "jar", "");
        MavenDependencyFixture.writeModule(root, "test.selection", "library", "jar", "");
        writePlugin("provider", "library");
        var first = root.resolve("repo/test/selection/library/1");
        var second = Files.createDirectories(first.resolveSibling("2"));
        Files.copy(first.resolve("library-1.jar"), second.resolve("library-2.jar"));
        Files.writeString(
                second.resolve("library-2.pom"),
                Files.readString(first.resolve("library-1.pom"))
                        .replace("<version>1</version>", "<version>2</version>")
                        .replace(
                                "<dependencies></dependencies>",
                                "<dependencies>" + MavenDependencyFixture.dependency("test.selection", "added")
                                        + "</dependencies>"));
        writeBuild(ith, """
                implementation("test.selection:provider:1")
                implementation("test.selection:library:%s")
                implementation("test.selection:added:1")
                """.formatted(mode.equals("conflict") ? "2" : "1"));
        appendBuild(
                ith,
                switch (mode) {
                    case "force" ->
                        "configurations.configureEach { resolutionStrategy.force(\"test.selection:library:2\") }";
                    case "constraint" ->
                        "dependencies { constraints { implementation(\"test.selection:library:2\") } }";
                    case "substitution" ->
                        "configurations.configureEach { resolutionStrategy.dependencySubstitution { substitute(module(\"test.selection:library:1\")).using(module(\"test.selection:library:2\")) } }";
                    default -> "";
                });
        ith.gradleRunner().withArguments("jpi").build();
        try (var archive = archive(ith)) {
            assertThat(archive.getEntry("WEB-INF/lib/added-1.jar")).isNotNull();
        }
        assertThat(license(ith)).contains("artifactId=\"added\"");
    }

    @ParameterizedTest
    @CsvSource({"false,false", "true,false", "true,true"})
    void prepareRunUsesHplOnlyForMatchingSelectedPluginIdentity(boolean customVariant, boolean versionOnly)
            throws Exception {
        var ith = fixture();
        var root = tempDir.toPath();
        Files.writeString(
                root.resolve("settings.gradle.kts"), "rootProject.name = \"test-plugin\"\ninclude(\"provider\")");
        var producer = Files.createDirectories(root.resolve("provider"));
        Files.writeString(
                producer.resolve("build.gradle.kts"),
                getBasePluginConfig()
                        + """
                jenkinsPlugin { pluginId.set("provider"); fixedVersion.set("1.0.0"); versionSource.set(org.jenkinsci.gradle.plugins.jpi2.VersionSource.FIXED) }
                val customArchive = tasks.register<Zip>("customArchive") {
                    from("build.gradle.kts")
                    archiveFileName.set("custom.zip")
                }
                configurations.create("customPlugin") {
                    isCanBeConsumed = true
                    isCanBeResolved = false
                    attributes.attribute(org.jenkinsci.gradle.plugins.jpi2.ArtifactType.ARTIFACT_TYPE_ATTRIBUTE, objects.named("default"))
                    outgoing.artifact(customArchive)
                    outgoing.capability("com.example:custom-provider:1.0.0")
                    outgoing.attributes.attribute(Attribute.of("org.jenkinsci.gradle.plugins.jpi2.plugin.id", String::class.java), "custom-provider")
                    outgoing.attributes.attribute(Attribute.of("org.jenkinsci.gradle.plugins.jpi2.plugin.version", String::class.java), "2.0")
                }
                """.replace("\"custom-provider\"", versionOnly ? "\"provider\"" : "\"custom-provider\""));
        writeBuild(
                ith, (versionOnly ? "" : "runtimeOnly(\"com.example:provider:1.0.0\")\n") + (customVariant ? """
                runtimeOnly(project(mapOf("path" to ":provider", "configuration" to "customPlugin")))
                """ : ""));
        appendBuild(ith, """
                configurations.configureEach {
                    resolutionStrategy.dependencySubstitution {
                        substitute(module("com.example:provider")).using(project(":provider"))
                    }
                }
                """);
        var runner = ith.gradleRunner().withArguments("prepareRun", "--configuration-cache");
        var result = runner.build();
        assertThat(result.task(":provider:jpi")).isNull();
        if (versionOnly) {
            assertThat(ith.inProjectDir("work/plugins/provider.hpl")).doesNotExist();
            assertThat(ith.inProjectDir("work/plugins/provider.jpi")).exists();
        } else {
            assertThat(ith.inProjectDir("work/plugins/provider.hpl")).exists();
            assertThat(ith.inProjectDir("work/plugins/provider.jpi")).doesNotExist();
        }
        if (customVariant && !versionOnly)
            assertThat(ith.inProjectDir("work/plugins/custom-provider.jpi")).exists();
        assertThat(runner.build().getOutput()).contains("Reusing configuration cache");
    }

    private void writeZipProducer(Path directory, String name, boolean bothVariants) throws Exception {
        Files.createDirectories(directory.resolve("content"));
        Files.writeString(directory.resolve("content/payload.txt"), "plugin fixture");
        Files.writeString(directory.resolve("settings.gradle.kts"), "rootProject.name = \"%s\"".formatted(name));
        var build = new StringBuilder(getBasePluginConfig() + """
                jenkinsPlugin { versionSource.set(org.jenkinsci.gradle.plugins.jpi2.VersionSource.GIT) }
                val pluginType = org.jenkinsci.gradle.plugins.jpi2.ArtifactType.ARTIFACT_TYPE_ATTRIBUTE
                configurations.configureEach { attributes.attribute(pluginType, objects.named("pluginJar")) }
                """);
        for (var id : bothVariants ? List.of("alpha", "beta") : List.of(name)) {
            build.append("""
                    val %1$sArchive = tasks.register<Zip>("%1$sArchive") {
                        from("content")
                        destinationDirectory.set(layout.buildDirectory.dir("%1$s"))
                        archiveFileName.set("shared.zip")
                    }
                    configurations.create("%1$sPluginElements") {
                        isCanBeResolved = false
                        isCanBeConsumed = true
                        attributes.attribute(pluginType, objects.named("default"))
                        outgoing.artifact(%1$sArchive)
                        outgoing.attributes.attribute(Attribute.of("org.jenkinsci.gradle.plugins.jpi2.plugin.id", String::class.java), "%1$s")
                        outgoing.attributes.attribute(Attribute.of("org.jenkinsci.gradle.plugins.jpi2.plugin.version", String::class.java), "1.0-%1$s")
                        %2$s
                    }
                    """.formatted(
                            id,
                            bothVariants && id.equals("beta")
                                    ? "outgoing.capability(\"com.example:provider-beta:1.0.0\")"
                                    : ""));
        }
        Files.writeString(directory.resolve("build.gradle.kts"), build);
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
