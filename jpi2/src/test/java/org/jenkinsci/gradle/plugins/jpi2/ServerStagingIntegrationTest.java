package org.jenkinsci.gradle.plugins.jpi2;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.DynamicTest.dynamicTest;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.HashMap;
import java.util.UUID;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.jar.JarInputStream;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;
import java.util.stream.Stream;
import org.apache.commons.io.FileUtils;
import org.gradle.testkit.runner.TaskOutcome;
import org.gradle.util.GradleVersion;
import org.jenkinsci.gradle.plugins.jpi.IntegrationTestHelper;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.CleanupMode;
import org.junit.jupiter.api.io.TempDir;

class ServerStagingIntegrationTest extends V2IntegrationTestBase {
    @Test
    @DisabledOnOs(OS.WINDOWS)
    void symlinksCachedPluginsOnlyWhenEnabled() throws Exception {
        var ith = new IntegrationTestHelper(tempDir, "8.14");
        configureBuildWithOssPluginDependency(ith);
        Files.writeString(ith.inProjectDir("build.gradle.kts").toPath(), """
                tasks.withType<Sync>().configureEach {
                    if (name == "prepareServer" || name == "prepareRun") {
                        val gitArchiveName = project.providers.gradleProperty("test.gitArchiveName").orElse("git-dev.hpi").get()
                        rename("git-5.7.0.hpi", "git-dev.hpi")
                        eachFile { if (name == "git-dev.hpi") path = "nested/$gitArchiveName" }
                        inputs.property("gitArchiveName", gitArchiveName)
                        preserve { include("manual.jpi") }
                    }
                }
                """, StandardOpenOption.APPEND);
        var runner = ith.gradleRunner();
        var archive = ith.inProjectDir("work/plugins/nested/git-dev.jpi").toPath();

        runner.withArguments("prepareServer", "--configuration-cache", "--max-workers=2")
                .build();
        var original = Files.readAllBytes(archive);
        assertThat(Files.isSymbolicLink(archive)).isFalse();

        // Use a project property for server and a command-line override for hplRun.
        var properties = ith.inProjectDir("gradle.properties").toPath();
        Files.writeString(
                properties, "\norg.jenkinsci.gradle.jpi2.symlinkCachedPlugins=true\n", StandardOpenOption.APPEND);
        runner.build();
        var cacheFile = Files.readSymbolicLink(archive);
        assertThat(cacheFile.toString()).contains("files-2.1");
        assertThat(Files.readAllBytes(cacheFile)).isEqualTo(original);
        assertThat(Files.isSymbolicLink(
                        ith.inProjectDir("work/plugins/test-plugin.jpi").toPath()))
                .isFalse();

        var reused = runner.build();
        assertThat(reused.getOutput()).contains("Reusing configuration cache.");
        assertThat(reused.task(":prepareServer").getOutcome()).isEqualTo(TaskOutcome.UP_TO_DATE);

        var manual = ith.inProjectDir("work/plugins/manual.jpi").toPath();
        Files.createSymbolicLink(manual, cacheFile);
        var inode = Files.getAttribute(archive, "unix:ino", LinkOption.NOFOLLOW_LINKS);
        var resources = ith.mkDirInProjectDir("src/main/resources");
        Files.writeString(resources.toPath().resolve("rebuild.txt"), "rebuild");
        assertThat(runner.build().task(":prepareServer").getOutcome()).isEqualTo(TaskOutcome.SUCCESS);
        assertThat(Files.getAttribute(archive, "unix:ino", LinkOption.NOFOLLOW_LINKS))
                .isEqualTo(inode);
        assertThat(Files.readSymbolicLink(manual)).isEqualTo(cacheFile);

        var missingManualArchive = cacheFile.resolveSibling("missing-manual.hpi");
        Files.delete(manual);
        Files.createSymbolicLink(manual, missingManualArchive);
        runner.build();
        assertThat(runner.build().task(":prepareServer").getOutcome()).isEqualTo(TaskOutcome.UP_TO_DATE);
        assertThat(Files.readSymbolicLink(manual)).isEqualTo(missingManualArchive);
        Files.delete(manual);
        Files.createSymbolicLink(manual, cacheFile);

        var sourcePermissions = Files.getPosixFilePermissions(cacheFile);
        var ownerOnly = PosixFilePermissions.fromString("rw-------");
        var requestedMode = sourcePermissions.equals(ownerOnly) ? "0644" : "0600";
        var requestedPermissions =
                requestedMode.equals("0600") ? ownerOnly : PosixFilePermissions.fromString("rw-r--r--");
        Files.writeString(
                ith.inProjectDir("build.gradle.kts").toPath(), """
                tasks.named<Sync>("prepareServer") {
                    filePermissions { unix("%s") }
                }
                """.formatted(requestedMode), StandardOpenOption.APPEND);
        runner.build();
        assertThat(Files.isSymbolicLink(archive)).isFalse();
        assertThat(Files.getPosixFilePermissions(archive)).isEqualTo(requestedPermissions);
        assertThat(Files.getPosixFilePermissions(cacheFile)).isEqualTo(sourcePermissions);
        assertThat(Files.readAllBytes(archive)).isEqualTo(original);

        runner.withArguments(
                        "prepareRun",
                        "-Porg.jenkinsci.gradle.jpi2.symlinkCachedPlugins=true",
                        "--configuration-cache",
                        "--max-workers=2")
                .build();
        assertThat(Files.readSymbolicLink(archive)).isEqualTo(cacheFile);
        assertThat(Files.isSymbolicLink(
                        ith.inProjectDir("work/plugins/test-plugin.hpl").toPath()))
                .isFalse();

        Files.delete(archive);
        Files.createSymbolicLink(archive, cacheFile.resolveSibling("missing.hpi"));
        var repaired = runner.build();
        assertThat(repaired.getOutput()).contains("Reusing configuration cache.");
        assertThat(Files.readSymbolicLink(archive)).isEqualTo(cacheFile);

        runner.withArguments(
                        "prepareRun",
                        "-Ptest.gitArchiveName=Git-dev.hpi",
                        "-Porg.jenkinsci.gradle.jpi2.symlinkCachedPlugins=true",
                        "--configuration-cache",
                        "--max-workers=2")
                .build();
        try (var entries = Files.list(archive.getParent())) {
            assertThat(entries.map(path -> path.getFileName().toString())).containsExactly("Git-dev.jpi");
        }
        var renamedArchive = archive.resolveSibling("Git-dev.jpi");
        assertThat(Files.readSymbolicLink(renamedArchive)).isEqualTo(cacheFile);

        runner.withArguments(
                        "prepareRun",
                        "-Ptest.gitArchiveName=Git-dev.hpi",
                        "-Porg.jenkinsci.gradle.jpi2.symlinkCachedPlugins=false",
                        "--configuration-cache",
                        "--max-workers=2")
                .build();
        assertThat(Files.isSymbolicLink(renamedArchive)).isFalse();
        assertThat(Files.readAllBytes(renamedArchive)).isEqualTo(original);
        assertThat(Files.readAllBytes(cacheFile)).isEqualTo(original);
        assertThat(Files.readSymbolicLink(manual)).isEqualTo(cacheFile);

        assertThat(runner.build().task(":prepareRun").getOutcome()).isEqualTo(TaskOutcome.UP_TO_DATE);
        // Simulate a sibling worktree linking the same archive in the shared work directory.
        Files.delete(renamedArchive);
        Files.createSymbolicLink(renamedArchive, cacheFile);
        assertThat(runner.build().task(":prepareRun").getOutcome()).isEqualTo(TaskOutcome.SUCCESS);
        assertThat(Files.isRegularFile(renamedArchive, LinkOption.NOFOLLOW_LINKS))
                .isTrue();
        assertThat(Files.readAllBytes(renamedArchive)).isEqualTo(original);
        assertThat(Files.readAllBytes(cacheFile)).isEqualTo(original);
        assertThat(Files.getPosixFilePermissions(cacheFile)).isEqualTo(sourcePermissions);
        assertThat(Files.readSymbolicLink(manual)).isEqualTo(cacheFile);
        assertThat(runner.build().task(":prepareRun").getOutcome()).isEqualTo(TaskOutcome.UP_TO_DATE);

        runner.withArguments(
                        "prepareRun",
                        "-Porg.jenkinsci.gradle.jpi2.symlinkCachedPlugins=true",
                        "--configuration-cache",
                        "--max-workers=2")
                .build();
        try (var entries = Files.list(archive.getParent())) {
            assertThat(entries.map(path -> path.getFileName().toString())).containsExactly("git-dev.jpi");
        }
        assertThat(Files.readSymbolicLink(archive)).isEqualTo(cacheFile);
        assertThat(Files.readAllBytes(cacheFile)).isEqualTo(original);
    }

    @Test
    @EnabledIf("gradleLacksCopyPermissions")
    void copiesCachedPluginsBeforeGradle83() throws Exception {
        var ith = new IntegrationTestHelper(tempDir, "8.0");
        Files.writeString(ith.inProjectDir("settings.gradle").toPath(), "rootProject.name = 'test-plugin'\n");
        Files.writeString(ith.inProjectDir("build.gradle").toPath(), """
                plugins { id 'org.jenkins-ci.jpi2' }
                group = 'com.example'
                version = '1.0.0'
                repositories {
                    mavenCentral()
                    maven { url = uri('https://repo.jenkins-ci.org/public') }
                }
                dependencies { implementation 'org.jenkins-ci.plugins:git:5.7.0' }
                """);
        var runner = ith.gradleRunner()
                .withArguments(
                        "prepareServer",
                        "prepareRun",
                        "-Porg.jenkinsci.gradle.jpi2.symlinkCachedPlugins=true",
                        "--configuration-cache",
                        "--max-workers=2");

        runner.build();

        var archive = ith.inProjectDir("work/plugins/git.jpi").toPath();
        assertThat(Files.isRegularFile(archive, LinkOption.NOFOLLOW_LINKS)).isTrue();
        assertThat(runner.build().getOutput()).contains("Reusing configuration cache.");
    }

    static boolean gradleLacksCopyPermissions() {
        return IntegrationTestHelper.getGradleVersionForTest("8.0")
                        .getBaseVersion()
                        .compareTo(GradleVersion.version("8.3"))
                < 0;
    }

    @Test
    @DisabledOnOs(OS.WINDOWS)
    void restoresEvictedCacheArchiveBeforeStaging(@TempDir(cleanup = CleanupMode.ALWAYS) Path cacheFixture)
            throws Exception {
        var ith = new IntegrationTestHelper(tempDir, "8.14");
        configureSimpleBuild(ith);
        var module = "eviction-" + UUID.randomUUID();
        var root = tempDir.toPath();
        writeArtifact(root, module, "1.0", "", "hpi");
        var repository = root.resolve("repo");
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/test/staging/", exchange -> {
            try (exchange) {
                var request = repository
                        .resolve(exchange.getRequestURI().getPath().substring(1))
                        .normalize();
                if (!request.startsWith(repository) || !Files.isRegularFile(request)) {
                    exchange.sendResponseHeaders(404, -1);
                } else if (exchange.getRequestMethod().equals("HEAD")) {
                    exchange.getResponseHeaders().set("Content-Length", Long.toString(Files.size(request)));
                    exchange.sendResponseHeaders(200, -1);
                } else {
                    exchange.sendResponseHeaders(200, Files.size(request));
                    Files.copy(request, exchange.getResponseBody());
                }
            }
        });
        server.start();
        try {
            Files.writeString(
                    ith.inProjectDir("build.gradle.kts").toPath(),
                    getBasePluginConfig() + """
                    repositories {
                        maven {
                            url = uri("http://127.0.0.1:%d")
                            isAllowInsecureProtocol = true
                            content { includeGroup("test.staging") }
                        }
                    }
                    dependencies { implementation("test.staging:%s:1.0@hpi") }
                    """.formatted(server.getAddress().getPort(), module));
            var runner = ith.gradleRunner()
                    .withTestKitDir(cacheFixture.resolve("seed").toFile())
                    .withArguments(
                            "prepareRun",
                            "-Porg.jenkinsci.gradle.jpi2.symlinkCachedPlugins=true",
                            "--configuration-cache",
                            "--max-workers=2");
            var staged = root.resolve("work/plugins/" + module + ".jpi");
            runner.build();
            var cacheFile = Files.readSymbolicLink(staged);
            var payload = Files.readAllBytes(cacheFile);
            assertThat(runner.build().getOutput()).contains("Reusing configuration cache.");

            Files.delete(cacheFile);

            assertThat(runner.build().getOutput()).contains("configuration cache cannot be reused");
            assertThat(Files.readSymbolicLink(staged)).isEqualTo(cacheFile);
            assertThat(Files.readAllBytes(staged)).isEqualTo(payload);

            var sharedCache = cacheFixture.resolve("shared-cache");
            var sharedModules = sharedCache.resolve("modules-2");
            var modules = cacheFile.getRoot().resolve(cacheFile.subpath(0, cacheFile.getNameCount() - 6));
            var artifactDirectory = Path.of("files-2.1", "test.staging", module);
            FileUtils.copyDirectory(
                    modules.resolve(artifactDirectory).toFile(),
                    sharedModules.resolve(artifactDirectory).toFile());
            try (var metadata = Files.newDirectoryStream(modules, "metadata-*")) {
                for (var directory : metadata) {
                    FileUtils.copyDirectory(
                            directory.toFile(),
                            sharedModules.resolve(directory.getFileName()).toFile());
                }
            }
            var sharedArchive = sharedModules.resolve(modules.relativize(cacheFile));
            var environment = new HashMap<>(System.getenv());
            environment.put("GRADLE_RO_DEP_CACHE", sharedCache.toString());
            runner.withTestKitDir(cacheFixture.resolve("consumer").toFile())
                    .withEnvironment(environment)
                    .build();

            assertThat(Files.readSymbolicLink(staged)).isEqualTo(sharedArchive);
            assertThat(Files.readAllBytes(staged)).isEqualTo(payload);
        } finally {
            server.stop(0);
        }
    }

    @Test
    void nestedProjectDependenciesKeepTheirNames() throws Exception {
        var ith = new IntegrationTestHelper(tempDir, "8.14");
        configureModuleWithNestedDependencies(ith);

        ith.gradleRunner()
                .withArguments(":plugin-four:prepareServer", "--max-workers=2")
                .build();

        assertThat(ith.inProjectDir("plugin-four/work/plugins/plugin-three.jpi"))
                .exists();
        assertThat(ith.inProjectDir("plugin-four/work/plugins/git.jpi")).exists();
        assertThat(ith.inProjectDir("plugin-four/work/plugins/null.jpi")).doesNotExist();
    }

    @Test
    void prepareServerStagesPluginsAndReusesConfigurationCache() throws Exception {
        assertStaging("prepareServer");
    }

    @Test
    void prepareRunStagesPluginsAndReusesConfigurationCache() throws Exception {
        assertStaging("prepareRun");
    }

    private void assertStaging(String task) throws Exception {
        var ith = new IntegrationTestHelper(tempDir, "8.14");
        configureBuildWithOssPluginDependency(ith);
        var runner = ith.gradleRunner().withArguments(task, "--configuration-cache", "--max-workers=2");

        runner.build();
        assertThat(ith.inProjectDir("work/plugins/git.jpi")).exists();
        assertThat(ith.inProjectDir("work/plugins/workflow-step-api.jpi")).exists();
        assertThat(ith.inProjectDir("work/plugins/test-plugin." + (task.equals("prepareRun") ? "hpl" : "jpi")))
                .exists();

        var second = runner.build();
        assertThat(second.getOutput()).contains("Reusing configuration cache.");
        assertThat(second.task(":" + task).getOutcome()).isEqualTo(TaskOutcome.UP_TO_DATE);

        var original =
                Files.readAllBytes(ith.inProjectDir("work/plugins/git.jpi").toPath());
        FileUtils.deleteDirectory(ith.inProjectDir("work/plugins"));
        var restored = runner.build();
        assertThat(restored.getOutput()).contains("Reusing configuration cache.");
        assertThat(restored.task(":" + task).getOutcome()).isEqualTo(TaskOutcome.SUCCESS);
        assertThat(Files.readAllBytes(ith.inProjectDir("work/plugins/git.jpi").toPath()))
                .isEqualTo(original);
        assertThat(ith.inProjectDir("work/plugins/test-plugin." + (task.equals("prepareRun") ? "hpl" : "jpi")))
                .exists();
    }

    @TestFactory
    Stream<DynamicTest> stagesArchiveExtensionsAndClassifiers() {
        return Stream.of("prepareServer", "prepareRun")
                .flatMap(task -> Stream.of("jpi", "hpi", "custom")
                        .map(extension ->
                                dynamicTest(task + " with " + extension, () -> assertArchiveNames(task, extension))));
    }

    private void assertArchiveNames(String task, String extension) throws Exception {
        var directory = Files.createDirectory(tempDir.toPath().resolve(task + "-" + extension));
        var ith = new IntegrationTestHelper(directory.toFile(), "8.14");
        configureSimpleBuild(ith);
        for (var packaging : new String[] {"hpi", "jpi"}) {
            writeArtifact(directory, "plugin-" + packaging, "1.0", "", packaging);
        }
        writeArtifact(directory, "classified", "1.0", "-linux", "hpi");
        Files.writeString(
                ith.inProjectDir("build.gradle.kts").toPath(), getBasePluginConfig() + """
                repositories { maven { url = uri("repo") } }
                jenkinsPlugin { archiveExtension.set("%s") }
                dependencies {
                    implementation("test.staging:plugin-hpi:1.0@hpi")
                    implementation("test.staging:plugin-jpi:1.0@jpi")
                    implementation("test.staging:classified:1.0:linux@hpi")
                }
                """.formatted(extension));

        var runner = ith.gradleRunner().withArguments(task, "--configuration-cache", "--max-workers=2");
        runner.build();
        FileUtils.deleteDirectory(ith.inProjectDir("work/plugins"));
        var restored = runner.build();
        assertThat(restored.getOutput()).contains("Reusing configuration cache.");
        var stagedExtension = task.equals("prepareRun") ? "jpi" : extension;
        assertThat(ith.inProjectDir("work/plugins").list())
                .containsExactlyInAnyOrder(
                        "test-plugin." + (task.equals("prepareRun") ? "hpl" : extension),
                        "plugin-hpi." + stagedExtension,
                        "plugin-jpi." + stagedExtension,
                        "classified-linux." + stagedExtension);
        assertThat(Files.readAllBytes(ith.inProjectDir("work/plugins/classified-linux." + stagedExtension)
                        .toPath()))
                .isEqualTo(Files.readAllBytes(
                        directory.resolve("repo/test/staging/classified/1.0/classified-1.0-linux.hpi")));
    }

    private static void writeArtifact(Path directory, String name, String version, String classifier, String extension)
            throws IOException {
        var module = Files.createDirectories(directory.resolve("repo/test/staging/" + name + "/" + version));
        Files.writeString(module.resolve(name + "-" + version + ".pom"), """
                <project><modelVersion>4.0.0</modelVersion><groupId>test.staging</groupId>
                <artifactId>%s</artifactId><version>%s</version><packaging>%s</packaging></project>
                """.formatted(name, version, extension));
        try (var archive = new JarOutputStream(
                Files.newOutputStream(module.resolve(name + "-" + version + classifier + "." + extension)))) {
            archive.putNextEntry(new JarEntry("payload.txt"));
            archive.write((name + version + classifier).getBytes(StandardCharsets.UTF_8));
        }
    }

    @TestFactory
    Stream<DynamicTest> rebuildsAndRemovesPluginProjectDependencies() {
        return Stream.of("prepareServer", "prepareRun")
                .flatMap(task -> Stream.of(false, true)
                        .map(included -> dynamicTest(
                                task + (included ? " included build" : " nested project"),
                                () -> assertProjectDependencyChanges(task, included))));
    }

    private void assertProjectDependencyChanges(String task, boolean included) throws Exception {
        var root = Files.createDirectory(tempDir.toPath().resolve(task + (included ? "-included" : "-nested")));
        var ith = new IntegrationTestHelper(root.toFile(), "8.14");
        var producer = Files.createDirectories(root.resolve(included ? "producer-build/producer" : "producer"));
        Files.writeString(root.resolve("settings.gradle.kts"), included ? """
                rootProject.name = "test-plugin"
                includeBuild("producer-build")
                """ : """
                rootProject.name = "test-plugin"
                include("producer")
                """);
        if (included) {
            Files.writeString(root.resolve("producer-build/settings.gradle.kts"), """
                    rootProject.name = "producer-build"
                    include("producer")
                    """);
            Files.writeString(root.resolve("producer-build/build.gradle.kts"), "");
        }
        var producerScript = getBasePluginConfig() + (included ? """
                val pluginType = org.jenkinsci.gradle.plugins.jpi2.ArtifactType.ARTIFACT_TYPE_ATTRIBUTE
                configurations.configureEach {
                    attributes.attribute(pluginType, objects.named("pluginJar"))
                }
                configurations.create("jenkinsPluginElements") {
                    isCanBeResolved = false
                    isCanBeConsumed = true
                    attributes.attribute(pluginType, objects.named("default"))
                    outgoing.artifact(tasks.named("jpi"))
                }
                """ : "");
        Files.writeString(producer.resolve("build.gradle.kts"), producerScript);
        var resources = Files.createDirectories(producer.resolve("src/main/resources"));
        Files.writeString(resources.resolve("payload.txt"), "first");
        var dependency = included ? "\"com.example:producer:1.0.0\"" : "project(\":producer\")";
        var script = getBasePluginConfig() + "\ndependencies { implementation(" + dependency + ") }\n";
        Files.writeString(root.resolve("build.gradle.kts"), script);
        var runner = ith.gradleRunner().withArguments(task, "--configuration-cache", "--max-workers=2");
        var linked = task.equals("prepareRun") && !included;
        var staged = root.resolve("work/plugins/producer." + (linked ? "hpl" : "jpi"));
        var first = runner.build();
        var producerTask =
                (included ? ":producer-build" : "") + ":producer:" + (linked ? GenerateHplTask.TASK_NAME : "jpi");
        assertThat(first.task(producerTask).getOutcome()).isEqualTo(TaskOutcome.SUCCESS);
        assertProducerPayload(staged, linked, "first");

        Files.writeString(resources.resolve("payload.txt"), "second");
        FileUtils.deleteDirectory(root.resolve("work/plugins").toFile());
        var changed = runner.build();
        assertThat(changed.getOutput()).contains("Reusing configuration cache.");
        assertProducerPayload(staged, linked, "second");

        Files.writeString(producer.resolve("build.gradle.kts"), producerScript + "\nversion = \"2.0.0\"\n");
        runner.build();
        assertProducerPayload(staged, linked, "second");
        assertThat(root.resolve("work/plugins/producer-2.0.0.jpi")).doesNotExist();

        Files.writeString(root.resolve("build.gradle.kts"), getBasePluginConfig());
        runner.build();
        assertThat(staged).doesNotExist();
        assertThat(root.resolve("work/plugins/test-plugin." + (task.equals("prepareRun") ? "hpl" : "jpi")))
                .exists();
    }

    private static void assertProducerPayload(Path staged, boolean linked, String expected) throws Exception {
        if (!linked) {
            assertPluginPayload(staged, expected);
            return;
        }
        try (var input = Files.newInputStream(staged)) {
            var libraries = new Manifest(input).getMainAttributes().getValue("Libraries");
            var payload = Stream.of(libraries.split(","))
                    .map(Path::of)
                    .map(path -> path.resolve("payload.txt"))
                    .filter(Files::exists)
                    .findFirst()
                    .orElseThrow();
            assertThat(Files.readString(payload)).isEqualTo(expected);
        }
    }

    private static void assertPluginPayload(Path archive, String expected) throws Exception {
        try (var plugin = new JarFile(archive.toFile())) {
            var library = plugin.stream()
                    .filter(entry -> entry.getName().startsWith("WEB-INF/lib/producer-"))
                    .findFirst()
                    .orElseThrow();
            try (var nested = new JarInputStream(plugin.getInputStream(library))) {
                for (var entry = nested.getNextJarEntry(); entry != null; entry = nested.getNextJarEntry()) {
                    if (entry.getName().equals("payload.txt")) {
                        assertThat(new String(nested.readAllBytes(), StandardCharsets.UTF_8))
                                .isEqualTo(expected);
                        return;
                    }
                }
                throw new AssertionError("Plugin JAR did not contain payload.txt");
            }
        }
    }
}
