package org.jenkinsci.gradle.plugins.jpi2;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.rahulsom.formal.support.StateTable;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.jenkinsci.gradle.plugins.jpi.IntegrationTestHelper;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

class PackagingConformanceIntegrationTest extends V2IntegrationTestBase {
    private static final List<String> COMPONENTS = List.of("a", "b", "x", "y", "p", "e", "m");

    static Stream<Arguments> scenarios() {
        var directory = Path.of(System.getProperty("formal.alloy.exportDirectory"));
        return StateTable.read(
                        directory.resolve("PackagingFixtures.states.tsv"),
                        List.of("scenario", "roots", "core", "a", "b", "x", "y", "p", "e", "m", "expected", "legacy"))
                .stream()
                .map(row -> Arguments.of(row.get("scenario"), row));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("scenarios")
    void matchesAlloyPackagingContract(String scenario, Map<String, String> row) throws Exception {
        var ith = new IntegrationTestHelper(tempDir, "8.14");
        initBuild(ith);
        for (var component : COMPONENTS) {
            writeModule(tempDir.toPath(), component, StateTable.stringList(row.get(component)));
        }
        Files.writeString(
                ith.inProjectDir("build.gradle.kts").toPath(),
                """
                import java.util.jar.JarFile
                import org.gradle.api.file.FileCollection
                import org.jenkinsci.gradle.plugins.jpi2.ArtifactType
                """ + getBasePluginConfig()
                        + """
                repositories {
                    exclusiveContent {
                        forRepository { maven { url = uri("repo") } }
                        filter { includeGroupByRegex("formal[.]fixture[.].*") }
                    }
                }
                val fixtureRuntime = configurations.create("fixtureRuntime") {
                    attributes.attribute(
                        ArtifactType.ARTIFACT_TYPE_ATTRIBUTE,
                        objects.named(ArtifactType::class.java, "default"))
                }
                val fixtureCore = configurations.create("fixtureCore")
                %s
                %s
                tasks.register("resolveFixture") {
                    doLast {
                        // Exercise the package-private resolver without publishing a new consumer API.
                        val type = Class.forName(
                            "org.jenkinsci.gradle.plugins.jpi2.RuntimeClasspathArtifacts", true,
                            ArtifactType::class.java.classLoader)
                        val constructor = type.declaredConstructors.single().apply { isAccessible = true }
                        val resolver = constructor.newInstance(project, fixtureRuntime, fixtureCore)
                        val method = type.getDeclaredMethod("getBundledLibraries").apply { isAccessible = true }
                        val libraries = method.invoke(resolver) as FileCollection
                        val ids = libraries.files.map { file ->
                            JarFile(file).use { jar ->
                                jar.getInputStream(jar.getJarEntry("component.txt")).bufferedReader().use { it.readText() }
                            }
                        }.sorted()
                        println("BUNDLED=" + ids.joinToString(","))
                    }
                }
                """.formatted(
                                        requests("fixtureRuntime", row.get("roots")),
                                        requests("fixtureCore", row.get("core"))));

        var result = ith.gradleRunner()
                .withArguments("resolveFixture", "--no-configuration-cache", "--offline", "--max-workers=2")
                .build();
        var actual = result.getOutput()
                .lines()
                .filter(line -> line.startsWith("BUNDLED="))
                .map(line -> line.substring("BUNDLED=".length()))
                .findFirst()
                .orElseThrow();
        assertThat(actual)
                .as("Alloy scenario %s (legacy policy: %s)", scenario, row.get("legacy"))
                .isEqualTo(String.join(
                        ",",
                        StateTable.stringList(row.get("expected")).stream()
                                .sorted()
                                .toList()));
    }

    private static String requests(String configuration, String values) {
        return StateTable.stringList(values).stream()
                .map(component -> "dependencies.add(\"" + configuration + "\", \"" + coordinate(component) + ":1.0"
                        + classifier(component) + "\")")
                .collect(Collectors.joining("\n"));
    }

    private static String coordinate(String component) {
        if (List.of("e", "m").contains(component)) return "formal.fixture.classified:classified";
        return "formal.fixture." + component + ":" + (List.of("x", "y").contains(component) ? "shared" : component);
    }

    private static String classifier(String component) {
        return component.equals("e") ? ":extra" : "";
    }

    private static void writeModule(Path root, String component, List<String> children) throws IOException {
        var coordinate = coordinate(component).split(":");
        var group = coordinate[0];
        var name = coordinate[1];
        var directory = Files.createDirectories(root.resolve("repo/" + group.replace('.', '/') + "/" + name + "/1.0"));
        var dependencies = new StringBuilder();
        for (var child : children) {
            var childCoordinate = coordinate(child).split(":");
            dependencies.append("""
                    <dependency><groupId>%s</groupId><artifactId>%s</artifactId><version>1.0</version>%s</dependency>
                    """.formatted(
                    childCoordinate[0], childCoordinate[1], child.equals("e") ? "<classifier>extra</classifier>" : ""));
        }
        Files.writeString(directory.resolve(name + "-1.0.pom"), """
                <project><modelVersion>4.0.0</modelVersion><groupId>%s</groupId><artifactId>%s</artifactId>
                <version>1.0</version><packaging>%s</packaging><dependencies>%s</dependencies></project>
                """.formatted(
                        group, name, component.equals("p") ? "hpi" : "jar", dependencies));
        for (var extension : component.equals("p") ? List.of("jar", "hpi") : List.of("jar")) {
            try (var jar = new JarOutputStream(Files.newOutputStream(
                    directory.resolve(name + "-1.0" + (component.equals("e") ? "-extra" : "") + "." + extension)))) {
                jar.putNextEntry(new JarEntry("component.txt"));
                jar.write(component.getBytes(StandardCharsets.UTF_8));
            }
        }
    }
}
