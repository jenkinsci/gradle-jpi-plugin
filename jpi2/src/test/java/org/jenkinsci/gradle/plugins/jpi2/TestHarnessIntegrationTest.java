package org.jenkinsci.gradle.plugins.jpi2;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.util.jar.Manifest;
import org.gradle.testkit.runner.GradleRunner;
import org.jenkinsci.gradle.plugins.jpi.IntegrationTestHelper;
import org.junit.jupiter.api.Test;

class TestHarnessIntegrationTest extends V2IntegrationTestBase {

    @Test
    void cleanConsumerTestBuildsTheSiblingPluginBeforeInstallingIt() throws IOException {
        var ith = new IntegrationTestHelper(tempDir, "8.14");
        initBuild(ith);
        Files.writeString(
                ith.inProjectDir("settings.gradle.kts").toPath(),
                "rootProject.name = \"test-plugin\"\ninclude(\"provider\")");
        ith.mkDirInProjectDir("provider");
        Files.writeString(ith.inProjectDir("provider/build.gradle.kts").toPath(), getBasePluginConfig());
        Files.writeString(ith.inProjectDir("build.gradle.kts").toPath(), getBasePluginConfig() + """
                dependencies { testImplementation(project(":provider")) }
                """);
        ith.mkDirInProjectDir("src/test/java/com/example");
        Files.writeString(
                ith.inProjectDir("src/test/java/com/example/DependencyTest.java")
                        .toPath(),
                """
                package com.example;
                import org.junit.jupiter.api.Test;
                import static org.junit.jupiter.api.Assertions.assertNotNull;
                class DependencyTest {
                    @Test void siblingPluginIsInstalled() {
                        assertNotNull(getClass().getClassLoader().getResource("test-dependencies/provider.jpi"));
                    }
                }
                """);
        var result = ith.gradleRunner()
                .withArguments("clean", ":provider:clean", "test")
                .build();
        assertThat(result.task(":provider:jpi")).isNotNull();
        assertThat(ith.inProjectDir("build/jpi-plugin/test/test-dependencies/provider.jpi"))
                .exists();
    }

    @Test
    void shouldHaveTestDependencies() throws IOException {
        // given
        var ith = new IntegrationTestHelper(tempDir, "8.14");
        initBuild(ith);
        Files.writeString(ith.inProjectDir("build.gradle.kts").toPath(), getBasePluginConfig());
        ith.mkDirInProjectDir("src/test/java/com/example/plugin");
        Files.writeString(
                ith.inProjectDir("src/test/java/com/example/plugin/PluginTest.java")
                        .toPath(), /* language=java */
                """
                package com.example.plugin;
                import org.junit.jupiter.api.Test;
                import org.jvnet.hudson.test.JenkinsRule;
                import org.jvnet.hudson.test.junit.jupiter.WithJenkins;
                import static org.junit.jupiter.api.Assertions.*;
                @WithJenkins
                public class PluginTest {
                    /** @noinspection JUnitMalformedDeclaration*/
                    @Test
                    void test(JenkinsRule j) {
                        var injector = j.jenkins.getInjector();
                        //noinspection DataFlowIssue
                        assertNotNull(injector);
                    }
                }
                """);

        GradleRunner gradleRunner = ith.gradleRunner();

        // when
        var result = gradleRunner.withArguments("test").build();

        // then
        assertThat(result.getOutput()).contains("BUILD SUCCESSFUL");

        // when
        result = gradleRunner
                .withArguments("dependencies", "--configuration=testCompileClasspath")
                .build();

        // then
        assertThat(result.getOutput())
                .contains("org.jenkins-ci.main:jenkins-test-harness:2414.v185474555e66")
                .contains("org.jenkins-ci.main:jenkins-core:2.492.3");
    }

    @Test
    void testCanAccessJpiDependencies() throws IOException {
        // given
        var ith = new IntegrationTestHelper(tempDir, "8.14");
        initBuild(ith);
        Files.writeString(
                ith.inProjectDir("build.gradle.kts").toPath(), getBasePluginConfig() + /* language=kotlin */ """
                dependencies {
                    implementation("org.jenkins-ci.plugins:git:5.7.0")
                }
                """);
        ith.mkDirInProjectDir("src/test/java/com/example/plugin");
        Files.writeString(
                ith.inProjectDir("src/test/java/com/example/plugin/PluginTest.java")
                        .toPath(), /* language=java */
                """
                package com.example.plugin;
                import org.junit.jupiter.api.Test;
                import static org.junit.jupiter.api.Assertions.*;
                import hudson.plugins.git.Branch;
                public class PluginTest {
                    @Test
                    void test() {
                        Branch branch = null;
                        assertNull(branch);
                    }
                }
                """);

        GradleRunner gradleRunner = ith.gradleRunner();

        // when
        var result = gradleRunner.withArguments("test").build();

        // then
        assertThat(result.getOutput()).contains("BUILD SUCCESSFUL");

        // when
        result = gradleRunner
                .withArguments("dependencies", "--configuration=testCompileClasspath")
                .build();

        // then
        assertThat(result.getOutput())
                .contains("org.jenkins-ci.main:jenkins-test-harness:2414.v185474555e66")
                .contains("org.jenkins-ci.main:jenkins-core:2.492.3");
    }

    @Test
    void shouldCustomizeJenkinsVersionAndTestHarnessVersion() throws IOException {
        // given
        var ith = new IntegrationTestHelper(tempDir, "8.14");
        initBuild(ith);
        Files.writeString(ith.inProjectDir("gradle.properties").toPath(), /* language=properties */ """
                jenkins.version=2.492.1
                jenkins.testharness.version=2411.v1e79b_0dc94b_7
                """);
        Files.writeString(ith.inProjectDir("build.gradle.kts").toPath(), getBasePluginConfig());
        ith.mkDirInProjectDir("src/test/java/com/example/plugin");
        Files.writeString(
                ith.inProjectDir("src/test/java/com/example/plugin/PluginTest.java")
                        .toPath(), /* language=java */
                """
                package com.example.plugin;
                import org.junit.jupiter.api.Test;
                import org.jvnet.hudson.test.JenkinsRule;
                import org.jvnet.hudson.test.junit.jupiter.WithJenkins;
                import static org.junit.jupiter.api.Assertions.*;
                @WithJenkins
                public class PluginTest {
                    /** @noinspection JUnitMalformedDeclaration*/
                    @Test
                    void test(JenkinsRule j) {
                        var injector = j.jenkins.getInjector();
                        //noinspection DataFlowIssue,ObviousNullCheck
                        assertNotNull(injector);
                    }
                }
                """);

        GradleRunner gradleRunner = ith.gradleRunner();

        // when
        var result = gradleRunner.withArguments("test").build();

        // then
        assertThat(result.getOutput()).contains("BUILD SUCCESSFUL");

        // when
        result = gradleRunner
                .withArguments("dependencies", "--configuration=testCompileClasspath")
                .build();

        // then
        assertThat(result.getOutput())
                .contains("org.jenkins-ci.main:jenkins-test-harness:2411.v1e79b_0dc94b_7")
                .contains("org.jenkins-ci.main:jenkins-core:2.492.1");
    }

    @Test
    void shouldCustomizeValuesViaExtensionAndSetters() throws IOException {
        // given
        var ith = new IntegrationTestHelper(tempDir, "8.14");
        initBuild(ith);
        Files.writeString(
                ith.inProjectDir("build.gradle.kts").toPath(), getBasePluginConfig() + /* language=kotlin */ """
                jenkinsPlugin {
                    jenkinsVersion.set("2.492.1")
                    testHarnessVersion.set("2411.v1e79b_0dc94b_7")
                    pluginId.set("custom-plugin-id")
                    displayName.set("Custom Plugin Name")
                }
                """);

        GradleRunner gradleRunner = ith.gradleRunner();

        // when
        var result = gradleRunner.withArguments("build").build();

        // then
        assertThat(result.getOutput()).contains("BUILD SUCCESSFUL");
        var manifest = ith.inProjectDir("build/jpi/META-INF/MANIFEST.MF");
        assertThat(manifest).exists();

        var manifestData = new Manifest(manifest.toURI().toURL().openStream()).getMainAttributes();
        assertThat(manifestData).isNotNull().isNotEmpty();
        assertThat(manifestData.getValue("Jenkins-Version")).isEqualTo("2.492.1");
        assertThat(manifestData.getValue("Short-Name")).isEqualTo("custom-plugin-id");
        assertThat(manifestData.getValue("Extension-Name")).isEqualTo("custom-plugin-id");
        assertThat(manifestData.getValue("Long-Name")).isEqualTo("Custom Plugin Name");

        // when
        result = gradleRunner
                .withArguments("dependencies", "--configuration=testCompileClasspath")
                .build();

        // then
        assertThat(result.getOutput())
                .contains("org.jenkins-ci.main:jenkins-test-harness:2411.v1e79b_0dc94b_7")
                .contains("org.jenkins-ci.main:jenkins-core:2.492.1");
    }

    @Test
    void shouldCustomizeValuesViaExtension() throws IOException {
        // given
        var ith = new IntegrationTestHelper(tempDir, "8.14");
        initBuild(ith);
        Files.writeString(
                ith.inProjectDir("build.gradle.kts").toPath(), getBasePluginConfig() + /* language=kotlin */ """
                jenkinsPlugin {
                    jenkinsVersion = "2.492.1"
                    testHarnessVersion = "2411.v1e79b_0dc94b_7"
                    pluginId = "custom-plugin-id"
                    displayName = "Custom Plugin Name"
                }
                """);

        GradleRunner gradleRunner = ith.gradleRunner();

        // when
        var result = gradleRunner.withArguments("build").build();

        // then
        assertThat(result.getOutput()).contains("BUILD SUCCESSFUL");
        var manifest = ith.inProjectDir("build/jpi/META-INF/MANIFEST.MF");
        assertThat(manifest).exists();

        var manifestData = new Manifest(manifest.toURI().toURL().openStream()).getMainAttributes();
        assertThat(manifestData).isNotNull().isNotEmpty();
        assertThat(manifestData.getValue("Jenkins-Version")).isEqualTo("2.492.1");
        assertThat(manifestData.getValue("Short-Name")).isEqualTo("custom-plugin-id");
        assertThat(manifestData.getValue("Extension-Name")).isEqualTo("custom-plugin-id");
        assertThat(manifestData.getValue("Long-Name")).isEqualTo("Custom Plugin Name");

        // when
        result = gradleRunner
                .withArguments("dependencies", "--configuration=testCompileClasspath")
                .build();

        // then
        assertThat(result.getOutput())
                .contains("org.jenkins-ci.main:jenkins-test-harness:2411.v1e79b_0dc94b_7")
                .contains("org.jenkins-ci.main:jenkins-core:2.492.1");
    }

    @Test
    void shouldCustomizeValuesViaExtensionAndGroovy() throws IOException {
        // given
        var ith = new IntegrationTestHelper(tempDir, "8.14");
        initBuild(ith);
        Files.writeString(ith.inProjectDir("build.gradle").toPath(), /* language=groovy */ """
                plugins {
                    id("org.jenkins-ci.jpi2")
                }
                repositories {
                    mavenCentral()
                    jenkinsPublic()
                }
                tasks.withType(Test) {
                    useJUnitPlatform()
                }
                jenkinsPlugin {
                    jenkinsVersion = "2.492.1"
                    testHarnessVersion = "2411.v1e79b_0dc94b_7"
                    pluginId = "custom-plugin-id"
                    displayName = "Custom Plugin Name"
                }
                """);

        GradleRunner gradleRunner = ith.gradleRunner();

        // when
        var result = gradleRunner.withArguments("build").build();

        // then
        assertThat(result.getOutput()).contains("BUILD SUCCESSFUL");
        var manifest = ith.inProjectDir("build/jpi/META-INF/MANIFEST.MF");
        assertThat(manifest).exists();

        var manifestData = new Manifest(manifest.toURI().toURL().openStream()).getMainAttributes();
        assertThat(manifestData).isNotNull().isNotEmpty();
        assertThat(manifestData.getValue("Jenkins-Version")).isEqualTo("2.492.1");
        assertThat(manifestData.getValue("Short-Name")).isEqualTo("custom-plugin-id");
        assertThat(manifestData.getValue("Extension-Name")).isEqualTo("custom-plugin-id");
        assertThat(manifestData.getValue("Long-Name")).isEqualTo("Custom Plugin Name");

        // when
        result = gradleRunner
                .withArguments("dependencies", "--configuration=testCompileClasspath")
                .build();

        // then
        assertThat(result.getOutput())
                .contains("org.jenkins-ci.main:jenkins-test-harness:2411.v1e79b_0dc94b_7")
                .contains("org.jenkins-ci.main:jenkins-core:2.492.1");
    }

    @Test
    void jpiDependenciesShouldBeInstalledAsPluginsNotJustOnClasspath() throws IOException {
        // given
        var ith = new IntegrationTestHelper(tempDir, "8.14");
        initBuild(ith);
        Files.writeString(
                ith.inProjectDir("build.gradle.kts").toPath(), getBasePluginConfig() + /* language=kotlin */ """
                dependencies {
                    implementation("org.jenkins-ci.plugins:git:5.7.0")
                }
                """);
        ith.mkDirInProjectDir("src/test/java/com/example/plugin");
        Files.writeString(
                ith.inProjectDir("src/test/java/com/example/plugin/PluginTest.java")
                        .toPath(), /* language=java */
                """
                package com.example.plugin;
                import org.junit.jupiter.api.Test;
                import org.jvnet.hudson.test.JenkinsRule;
                import org.jvnet.hudson.test.junit.jupiter.WithJenkins;
                import static org.junit.jupiter.api.Assertions.*;
                @WithJenkins
                public class PluginTest {
                    /** @noinspection JUnitMalformedDeclaration*/
                    @Test
                    void test(JenkinsRule j) {
                        // The git plugin is only usable at runtime if the Jenkins
                        // instance under test actually has it installed, not merely
                        // available on the classpath.
                        assertNotNull(j.jenkins.getPluginManager().getPlugin("git"),
                                "git plugin should be installed in the JenkinsRule instance");
                    }
                }
                """);

        GradleRunner gradleRunner = ith.gradleRunner();

        // when
        var result = gradleRunner.withArguments("test").build();

        // then
        assertThat(result.getOutput()).contains("BUILD SUCCESSFUL");
    }
}
