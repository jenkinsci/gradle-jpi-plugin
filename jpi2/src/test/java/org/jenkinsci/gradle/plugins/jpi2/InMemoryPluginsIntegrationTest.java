package org.jenkinsci.gradle.plugins.jpi2;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.StandardOpenOption;
import java.util.HashMap;
import org.gradle.testkit.runner.TaskOutcome;
import org.jenkinsci.gradle.plugins.jpi.IntegrationTestHelper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class InMemoryPluginsIntegrationTest extends V2IntegrationTestBase {
    @Test
    void selectsStrategyForBothLaunchModesAndReusesConfigurationCache() throws Exception {
        var ith = configureStrategyProbe();
        var runner =
                ith.gradleRunner().withArguments("writePluginStrategies", "--configuration-cache", "--max-workers=2");
        var output = ith.inProjectDir("build/strategies.txt").toPath();

        runner.build();
        assertThat(Files.readString(output)).isEqualTo("server=default\nhplRun=default");

        Files.writeString(
                ith.inProjectDir("gradle.properties").toPath(),
                "\norg.jenkinsci.gradle.jpi2.inMemoryPlugins=true\n",
                StandardOpenOption.APPEND);
        runner.build();
        assertThat(Files.readString(output))
                .isEqualTo("server=hudson.InMemoryPluginStrategy\nhplRun=hudson.InMemoryPluginStrategy");
        var reused = runner.build();
        assertThat(reused.getOutput()).contains("Reusing configuration cache.");
        assertThat(reused.task(":writePluginStrategies").getOutcome()).isEqualTo(TaskOutcome.UP_TO_DATE);

        runner.withArguments(
                        "writePluginStrategies",
                        "-Porg.jenkinsci.gradle.jpi2.inMemoryPlugins=false",
                        "--configuration-cache",
                        "--max-workers=2")
                .build();
        assertThat(Files.readString(output)).isEqualTo("server=default\nhplRun=default");

        runner.withArguments(
                        "writePluginStrategies",
                        "-Porg.jenkinsci.gradle.jpi2.inMemoryPlugins=true",
                        "--configuration-cache",
                        "--max-workers=2")
                .build();
        assertThat(Files.readString(output))
                .isEqualTo("server=hudson.InMemoryPluginStrategy\nhplRun=hudson.InMemoryPluginStrategy");
    }

    @Test
    void explicitTaskStrategyOverridesTheOption() throws Exception {
        var ith = configureStrategyProbe();
        Files.writeString(ith.inProjectDir("build.gradle.kts").toPath(), """
                tasks.withType<JavaExec>().configureEach {
                    systemProperty("hudson.PluginStrategy", "example.CustomPluginStrategy")
                }
                """, StandardOpenOption.APPEND);

        ith.gradleRunner()
                .withArguments(
                        "writePluginStrategies",
                        "-Porg.jenkinsci.gradle.jpi2.inMemoryPlugins=true",
                        "--configuration-cache",
                        "--max-workers=2")
                .build();

        assertThat(Files.readString(ith.inProjectDir("build/strategies.txt").toPath()))
                .isEqualTo("server=example.CustomPluginStrategy\nhplRun=example.CustomPluginStrategy");
    }

    @Test
    void preservesStrategyConfiguredBeforePluginApplication() throws Exception {
        var ith = configureStrategyProbe();
        var init = ith.inProjectDir("strategy.init.gradle").toPath();
        Files.writeString(init, """
                allprojects {
                    tasks.withType(JavaExec).configureEach {
                        systemProperty('hudson.PluginStrategy', 'example.CustomPluginStrategy')
                    }
                }
                """);
        ith.gradleRunner()
                .withArguments(
                        "writePluginStrategies",
                        "-I",
                        init.toString(),
                        "-Porg.jenkinsci.gradle.jpi2.inMemoryPlugins=true",
                        "--configuration-cache",
                        "--max-workers=2")
                .build();
        assertThat(Files.readString(ith.inProjectDir("build/strategies.txt").toPath()))
                .isEqualTo("server=example.CustomPluginStrategy\nhplRun=example.CustomPluginStrategy");
    }

    @ParameterizedTest
    @CsvSource({
        "true, *",
        "TRUE, *",
        "false, default",
        "'', default",
        "'   ', default",
        "'*,!bouncycastle-api', '*,!bouncycastle-api'",
        "'structs,cloudbees-folder', 'structs,cloudbees-folder'",
        "!bouncycastle-api, !bouncycastle-api"
    })
    void forwardsPluginSelection(String selection, String expected) throws Exception {
        var ith = configureStrategyProbe();
        ith.gradleRunner()
                .withArguments(
                        "writePluginSelections",
                        "writePluginStrategies",
                        "-Porg.jenkinsci.gradle.jpi2.inMemoryPlugins=" + selection,
                        "--configuration-cache",
                        "--max-workers=2")
                .build();
        assertThat(Files.readString(ith.inProjectDir("build/selections.txt").toPath()))
                .isEqualTo("server=" + expected + "\nhplRun=" + expected);
        var strategy = expected.equals("default") ? "default" : "hudson.InMemoryPluginStrategy";
        assertThat(Files.readString(ith.inProjectDir("build/strategies.txt").toPath()))
                .isEqualTo("server=" + strategy + "\nhplRun=" + strategy);
    }

    @ParameterizedTest
    @CsvSource({
        "org.jenkinsci.gradle.jpi2.inMemoryPlugins, '*,!bouncycastle-api'",
        "org.jenkinsci.gradle.jpi2.symlinkCachedPlugins, true"
    })
    void verificationTracksEffectiveOptionsFromEnvironment(String property, String value) throws Exception {
        var ith = configureStrategyProbe();
        Files.writeString(ith.inProjectDir("build.gradle.kts").toPath(), """
                tasks.matching { it.name == "testServer" || it.name == "testHplRun" }.configureEach {
                    setActions(listOf(Action<Task> {
                        outputs.files.singleFile.apply { parentFile.mkdirs(); writeText("success") }
                    }))
                }
                """, StandardOpenOption.APPEND);
        var environment = new HashMap<>(System.getenv());
        var runner = ith.gradleRunner()
                .withArguments("testServer", "testHplRun", "--configuration-cache", "--max-workers=2")
                .withEnvironment(environment);
        runner.build();
        assertThat(runner.build().task(":testServer").getOutcome()).isEqualTo(TaskOutcome.UP_TO_DATE);
        assertThat(runner.build().task(":testHplRun").getOutcome()).isEqualTo(TaskOutcome.UP_TO_DATE);
        environment.put("ORG_GRADLE_PROJECT_" + property, value);
        runner.withEnvironment(environment);
        var changed = runner.build();
        assertThat(changed.task(":testServer").getOutcome()).isEqualTo(TaskOutcome.SUCCESS);
        assertThat(changed.task(":testHplRun").getOutcome()).isEqualTo(TaskOutcome.SUCCESS);
        var unchanged = runner.build();
        assertThat(unchanged.getOutput()).contains("Reusing configuration cache.");
        assertThat(unchanged.task(":testServer").getOutcome()).isEqualTo(TaskOutcome.UP_TO_DATE);
        assertThat(unchanged.task(":testHplRun").getOutcome()).isEqualTo(TaskOutcome.UP_TO_DATE);
    }

    private IntegrationTestHelper configureStrategyProbe() throws Exception {
        var ith = new IntegrationTestHelper(tempDir, "8.14");
        configureSimpleBuild(ith);
        Files.writeString(ith.inProjectDir("build.gradle.kts").toPath(), """
                tasks.register("writePluginStrategies") {
                    val strategies = listOf("server", "hplRun").joinToString("\\n") { name ->
                        val strategy = tasks.named<JavaExec>(name).get().systemProperties["hudson.PluginStrategy"] ?: "default"
                        "$name=$strategy"
                    }
                    val output = layout.buildDirectory.file("strategies.txt")
                    inputs.property("strategies", strategies)
                    outputs.file(output)
                    doLast { output.get().asFile.writeText(strategies) }
                }
                """, StandardOpenOption.APPEND);
        Files.writeString(ith.inProjectDir("build.gradle.kts").toPath(), """
                tasks.register("writePluginSelections") {
                    val selections = listOf("server", "hplRun").joinToString("\\n") { name ->
                        val selection = tasks.named<JavaExec>(name).get().systemProperties["hudson.InMemoryPluginStrategy.plugins"] ?: "default"
                        "$name=$selection"
                    }
                    val output = layout.buildDirectory.file("selections.txt")
                    inputs.property("selections", selections)
                    outputs.file(output)
                    doLast { output.get().asFile.writeText(selections) }
                }
                """, StandardOpenOption.APPEND);
        return ith;
    }
}
