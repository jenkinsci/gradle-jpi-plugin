package org.jenkinsci.gradle.plugins.jpi2;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.util.jar.JarFile;
import java.util.jar.JarOutputStream;
import org.jenkinsci.gradle.plugins.jpi.IntegrationTestHelper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

class BundledLicenseMetadataIntegrationTest extends V2IntegrationTestBase {
    @Test
    void reportsOnlyLibrariesThatAreActuallyBundled() throws Exception {
        var ith = new IntegrationTestHelper(tempDir, "8.14");
        initBuild(ith);
        Files.writeString(ith.inProjectDir("build.gradle.kts").toPath(), getBasePluginConfig() + """
                dependencies {
                    implementation("org.jenkins-ci.plugins:jackson2-api:2.19.0-404.vb_b_0fd2fea_e10")
                    implementation("com.auth0:java-jwt:4.5.0")
                }
                """);

        ith.gradleRunner()
                .withArguments("generateLicenseInfo", "--configuration-cache")
                .build();

        var report =
                Files.readString(ith.inProjectDir("build/licenses/licenses.xml").toPath());
        assertThat(report)
                .contains("artifactId=\"java-jwt\"")
                .doesNotContain(
                        "artifactId=\"jackson-databind\"",
                        "artifactId=\"jackson-core\"",
                        "artifactId=\"jackson-annotations\"");
    }

    @Test
    void doesNotDownloadPluginArchivesToGenerateLicenses() throws Exception {
        var ith = new IntegrationTestHelper(tempDir, "8.14");
        initBuild(ith);
        var module = Files.createDirectories(tempDir.toPath().resolve("repo/test/license/plugin/1"));
        Files.writeString(module.resolve("plugin-1.pom"), """
                <project><modelVersion>4.0.0</modelVersion><groupId>test.license</groupId>
                <artifactId>plugin</artifactId><version>1</version><packaging>hpi</packaging></project>
                """);
        Files.writeString(ith.inProjectDir("build.gradle.kts").toPath(), getBasePluginConfig() + """
                repositories {
                    exclusiveContent {
                        forRepository { maven { url = uri("repo") } }
                        filter { includeGroup("test.license") }
                    }
                }
                dependencies { implementation("test.license:plugin:1") }
                """);

        ith.gradleRunner().withArguments("generateLicenseInfo").build();

        assertThat(ith.inProjectDir("build/licenses/licenses.xml")).exists();
    }

    @Test
    void doesNotDownloadDirectLibrariesProvidedByCore() throws Exception {
        var ith = new IntegrationTestHelper(tempDir, "8.14");
        initBuild(ith);
        var module = Files.createDirectories(tempDir.toPath().resolve("repo/test/license/provided/1"));
        Files.writeString(module.resolve("provided-1.pom"), """
                <project><modelVersion>4.0.0</modelVersion><groupId>test.license</groupId>
                <artifactId>provided</artifactId><version>1</version></project>
                """);
        Files.writeString(ith.inProjectDir("build.gradle.kts").toPath(), getBasePluginConfig() + """
                repositories {
                    exclusiveContent {
                        forRepository { maven { url = uri("repo") } }
                        filter { includeGroup("test.license") }
                    }
                }
                dependencies {
                    implementation("test.license:provided:1")
                    add("jenkinsCore", "test.license:provided:1")
                }
                """);

        ith.gradleRunner().withArguments("generateLicenseInfo").build();

        assertThat(Files.readString(
                        ith.inProjectDir("build/licenses/licenses.xml").toPath()))
                .doesNotContain("artifactId=\"provided\"");
    }

    @Test
    void excludesTransitiveCoreLibrariesFromArchiveAndLicenseMetadata() throws Exception {
        var ith = new IntegrationTestHelper(tempDir, "8.14");
        initBuild(ith);
        MavenDependencyFixture.writeModule(tempDir.toPath(), "test.license", "provided", "jar", "");
        MavenDependencyFixture.writeModule(
                tempDir.toPath(),
                "test.license",
                "library",
                "jar",
                MavenDependencyFixture.dependency("test.license", "provided"));
        Files.writeString(ith.inProjectDir("build.gradle.kts").toPath(), getBasePluginConfig() + """
                repositories {
                    exclusiveContent {
                        forRepository { maven { url = uri("repo") } }
                        filter { includeGroup("test.license") }
                    }
                }
                dependencies {
                    implementation("test.license:library:1")
                    add("jenkinsCore", "test.license:provided:1")
                }
                """);
        ith.gradleRunner().withArguments("jpi").build();
        try (var archive = new JarFile(ith.inProjectDir("build/libs/test-plugin-1.0.0.jpi"))) {
            assertThat(archive.getEntry("WEB-INF/lib/provided-1.jar")).isNull();
            assertThat(Files.readString(
                            ith.inProjectDir("build/licenses/licenses.xml").toPath()))
                    .doesNotContain("artifactId=\"provided\"");
        }
    }

    @ParameterizedTest
    @CsvSource({"core,true", "core,false", "plugin,true", "plugin,false"})
    void retainsClassifierJarAndLicenseWhenOnlyMainJarIsProvided(String provider, boolean direct) throws Exception {
        var ith = new IntegrationTestHelper(tempDir, "8.14");
        initBuild(ith);
        MavenDependencyFixture.writeModule(tempDir.toPath(), "test.license", "provided", "jar", "");
        var module = tempDir.toPath().resolve("repo/test/license/provided/1");
        Files.copy(module.resolve("provided-1.jar"), module.resolve("provided-1-extra.jar"));
        MavenDependencyFixture.writeModule(tempDir.toPath(), "test.license", "library", "jar", """
                <dependency><groupId>test.license</groupId><artifactId>provided</artifactId>
                <version>1</version><classifier>extra</classifier></dependency>
                """);
        MavenDependencyFixture.writeModule(
                tempDir.toPath(),
                "test.license",
                "plugin",
                "hpi",
                MavenDependencyFixture.dependency("test.license", "provided"));
        var plugin = tempDir.toPath().resolve("repo/test/license/plugin/1");
        Files.copy(plugin.resolve("plugin-1.hpi"), plugin.resolve("plugin-1.jar"));
        Files.writeString(
                ith.inProjectDir("build.gradle.kts").toPath(),
                getBasePluginConfig()
                        + """
                repositories {
                    exclusiveContent {
                        forRepository { maven { url = uri("repo") } }
                        filter { includeGroup("test.license") }
                    }
                }
                dependencies {
                    implementation("test.license:%s:1%s")
                    %s
                }
                """.formatted(
                                        direct ? "provided" : "library",
                                        direct ? ":extra" : "",
                                        provider.equals("core")
                                                ? "add(\"jenkinsCore\", \"test.license:provided:1\")"
                                                : "implementation(\"test.license:plugin:1\")"));
        ith.gradleRunner().withArguments("jpi", "--configuration-cache").build();
        try (var archive = new JarFile(ith.inProjectDir("build/libs/test-plugin-1.0.0.jpi"))) {
            assertThat(archive.getEntry("WEB-INF/lib/provided-1-extra.jar")).isNotNull();
            assertThat(archive.getEntry("WEB-INF/lib/provided-1.jar")).isNull();
        }
        assertThat(Files.readString(
                        ith.inProjectDir("build/licenses/licenses.xml").toPath()))
                .contains("artifactId=\"provided\"");
        assertThat(ith.gradleRunner()
                        .withArguments("jpi", "--configuration-cache")
                        .build()
                        .getOutput())
                .contains("Reusing configuration cache");
    }

    @ParameterizedTest
    @CsvSource({"core,extra", "plugin,extra", "core,zip", "plugin,zip"})
    void retainsMainJarWhenOnlyAnotherArtifactIsProvided(String provider, String artifact) throws Exception {
        var ith = new IntegrationTestHelper(tempDir, "8.14");
        initBuild(ith);
        MavenDependencyFixture.writeModule(tempDir.toPath(), "test.license", "provided", "jar", "");
        var module = tempDir.toPath().resolve("repo/test/license/provided/1");
        var suffix = artifact.equals("extra") ? "-extra.jar" : ".zip";
        Files.copy(module.resolve("provided-1.jar"), module.resolve("provided-1" + suffix));
        var selector = artifact.equals("extra") ? "<classifier>extra</classifier>" : "<type>zip</type>";
        MavenDependencyFixture.writeModule(tempDir.toPath(), "test.license", "plugin", "hpi", """
                <dependency><groupId>test.license</groupId><artifactId>provided</artifactId>
                <version>1</version>%s</dependency>
                """.formatted(selector));
        var plugin = tempDir.toPath().resolve("repo/test/license/plugin/1");
        Files.copy(plugin.resolve("plugin-1.hpi"), plugin.resolve("plugin-1.jar"));
        var request = "test.license:provided:1" + (artifact.equals("extra") ? ":extra" : "@zip");
        Files.writeString(
                ith.inProjectDir("build.gradle.kts").toPath(),
                getBasePluginConfig()
                        + """
                repositories {
                    exclusiveContent {
                        forRepository { maven { url = uri("repo") } }
                        filter { includeGroup("test.license") }
                    }
                }
                dependencies {
                    implementation("test.license:provided:1")
                    %s
                }
                """.formatted(
                                        provider.equals("core")
                                                ? "add(\"jenkinsCore\", \"" + request + "\")"
                                                : "implementation(\"test.license:plugin:1\")"));
        ith.gradleRunner().withArguments("jpi").build();
        try (var archive = new JarFile(ith.inProjectDir("build/libs/test-plugin-1.0.0.jpi"))) {
            assertThat(archive.getEntry("WEB-INF/lib/provided-1.jar")).isNotNull();
            assertThat(archive.getEntry("WEB-INF/lib/provided-1" + suffix)).isNull();
        }
        assertThat(Files.readString(
                        ith.inProjectDir("build/licenses/licenses.xml").toPath()))
                .contains("artifactId=\"provided\"");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void excludesDifferentVersionOfCoreLibraryFromArchiveAndLicenseMetadata(boolean direct) throws Exception {
        var ith = new IntegrationTestHelper(tempDir, "8.14");
        initBuild(ith);
        MavenDependencyFixture.writeModule(tempDir.toPath(), "test.license", "provided", "jar", "");
        var first = tempDir.toPath().resolve("repo/test/license/provided/1");
        var second = Files.createDirectories(first.resolveSibling("2"));
        Files.writeString(
                second.resolve("provided-2.pom"),
                Files.readString(first.resolve("provided-1.pom"))
                        .replace("<version>1</version>", "<version>2</version>"));
        Files.copy(first.resolve("provided-1.jar"), second.resolve("provided-2.jar"));
        MavenDependencyFixture.writeModule(tempDir.toPath(), "test.license", "version-two-library", "jar", "");
        Files.writeString(
                second.resolve("provided-2.pom"),
                Files.readString(second.resolve("provided-2.pom"))
                        .replace(
                                "<dependencies></dependencies>",
                                "<dependencies>"
                                        + MavenDependencyFixture.dependency("test.license", "version-two-library")
                                        + "</dependencies>"));
        MavenDependencyFixture.writeModule(
                tempDir.toPath(),
                "test.license",
                "library",
                "jar",
                MavenDependencyFixture.dependency("test.license", "provided"));
        Files.writeString(
                ith.inProjectDir("build.gradle.kts").toPath(),
                getBasePluginConfig() + """
                repositories {
                    exclusiveContent {
                        forRepository { maven { url = uri("repo") } }
                        filter { includeGroup("test.license") }
                    }
                }
                configurations.named("defaultRuntime") { resolutionStrategy.force("test.license:provided:2") }
                dependencies {
                    implementation("test.license:%s:1")
                    add("jenkinsCore", "test.license:provided:1")
                }
                """.formatted(direct ? "provided" : "library"));
        ith.gradleRunner().withArguments("jpi").build();
        try (var archive = new JarFile(ith.inProjectDir("build/libs/test-plugin-1.0.0.jpi"))) {
            assertThat(archive.getEntry("WEB-INF/lib/provided-2.jar")).isNull();
            assertThat(archive.getEntry("WEB-INF/lib/version-two-library-1.jar") != null)
                    .isEqualTo(!direct);
        }
        var report =
                Files.readString(ith.inProjectDir("build/licenses/licenses.xml").toPath());
        assertThat(report).doesNotContain("artifactId=\"provided\"");
        assertThat(report.contains("artifactId=\"version-two-library\"")).isEqualTo(!direct);
    }

    @Test
    void warnsWhenALibraryCannotBeResolved() throws Exception {
        var ith = new IntegrationTestHelper(tempDir, "8.14");
        initBuild(ith);
        Files.writeString(ith.inProjectDir("build.gradle.kts").toPath(), getBasePluginConfig() + """
                repositories {
                    exclusiveContent {
                        forRepository { maven { url = uri("repo") } }
                        filter { includeGroup("test.license") }
                    }
                }
                dependencies { runtimeOnly("test.license:missing:1") }
                """);
        var result = ith.gradleRunner().withArguments("generateLicenseInfo").build();
        assertThat(result.getOutput()).contains("License metadata is incomplete", "test.license:missing:1");
    }

    @Test
    void doesNotSnapshotGeneratedLocalLibraries() throws Exception {
        var ith = new IntegrationTestHelper(tempDir, "8.14");
        initBuild(ith);
        Files.writeString(ith.inProjectDir("build.gradle.kts").toPath(), getBasePluginConfig() + """
                dependencies {
                    implementation(fileTree(layout.buildDirectory.dir("generated-libs")))
                }
                """);
        var runner = ith.gradleRunner().withArguments("generateLicenseInfo", "--configuration-cache");
        runner.build();
        var directory = Files.createDirectories(tempDir.toPath().resolve("build/generated-libs"));
        try (var ignored = new JarOutputStream(Files.newOutputStream(directory.resolve("generated.jar")))) {}

        assertThat(runner.build().getOutput()).contains("Reusing configuration cache");
        ith.gradleRunner().withArguments("jpi").build();
        try (var archive = new JarFile(ith.inProjectDir("build/libs/test-plugin-1.0.0.jpi"))) {
            assertThat(archive.getEntry("WEB-INF/lib/generated.jar")).isNotNull();
        }
    }

    @Test
    void warnsWhenABundledLibraryHasNoPom() throws Exception {
        var ith = new IntegrationTestHelper(tempDir, "8.14");
        initBuild(ith);
        var module = Files.createDirectories(tempDir.toPath().resolve("repo/test/license/library/1"));
        try (var ignored = new JarOutputStream(Files.newOutputStream(module.resolve("library-1.jar")))) {}
        Files.writeString(ith.inProjectDir("build.gradle.kts").toPath(), getBasePluginConfig() + """
                repositories {
                    exclusiveContent {
                        forRepository {
                            maven {
                                url = uri("repo")
                                metadataSources { artifact() }
                            }
                        }
                        filter { includeGroup("test.license") }
                    }
                }
                dependencies { implementation("test.license:library:1") }
                """);

        var result = ith.gradleRunner().withArguments("generateLicenseInfo").build();

        assertThat(result.getOutput()).contains("License metadata is incomplete", "test.license:library:1");
        assertThat(ith.inProjectDir("build/licenses/licenses.xml")).exists();
    }
}
