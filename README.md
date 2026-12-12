# Gradle JPI plugin

[![CI](https://github.com/jenkinsci/gradle-jpi-plugin/workflows/CI/badge.svg)][ci-workflow]
[![Regression](https://github.com/jenkinsci/gradle-jpi-plugin/workflows/Regression/badge.svg)][regression-workflow]

[ci-workflow]: https://github.com/jenkinsci/gradle-jpi-plugin/actions?query=workflow%3ACI
[regression-workflow]: https://github.com/jenkinsci/gradle-jpi-plugin/actions?query=workflow%3ARegression

This repository contains two Gradle plugins for building Jenkins plugins.

- `org.jenkins-ci.jpi2` is the recommended plugin for modern Gradle builds and is the primary focus of this README.

- `org.jenkins-ci.jpi` remains available for older Gradle builds, and its documentation now lives in [docs/legacy-jpi.md](docs/legacy-jpi.md).
  It worked with Gradle 8.13.x and below.
  The last meaningful update to the legacy plugin was in 2025-02 in [v0.53.1](https://github.com/jenkinsci/gradle-jpi-plugin/releases/tag/v0.53.1).
  It was still being built until 2026-04, because we built both plugins in one build.
  As of [v0.58.0](https://github.com/jenkinsci/gradle-jpi-plugin/releases/tag/v0.53.1), the legacy plugin is no longer built or published, but the source code is still available in the repository history.
  This allows us to modernize the Gradle version used to build the plugin.

If you are moving an existing build forward, start with [docs/migrating-to-jpi2.md](docs/migrating-to-jpi2.md).

## Choosing a plugin

Use `org.jenkins-ci.jpi2` for Gradle 8 and newer.
Use `org.jenkins-ci.jpi` only when you must stay on an older Gradle release.
The legacy plugin has additional compatibility notes and historical configuration examples in [docs/legacy-jpi.md](docs/legacy-jpi.md).

## :warning: New OSS Plugins Rejected

As of December 2022, new OSS plugins will be [rejected by the Jenkins hosting team][213] until [hosting requirements][host-reqs] are met.
Hosting requirements are well-defined and expected to be a small amount of work, but this is not prioritized.
Contributions are welcome.
Existing OSS plugins can continue to use this plugin.
Plugins not hosted by the Jenkins infra team, such as internal-only plugins, are not impacted.

[213]: https://github.com/jenkinsci/gradle-jpi-plugin/issues/213
[host-reqs]: https://github.com/jenkinsci/gradle-jpi-plugin/milestone/10

## JPI2 Quick Start

Add the plugin to your `build.gradle.kts`.

```kotlin
plugins {
    id("org.jenkins-ci.jpi2") version "<current-version>"
}

group = "org.jenkins-ci.plugins"
version = "1.0.0-SNAPSHOT"
description = "A Jenkins plugin built with Gradle"

repositories {
    mavenCentral()
    jenkinsPublic()
}

// `jenkinsPublic()` adds the Jenkins public repository (`https://repo.jenkins-ci.org/public/`).
// `jenkinsIncrementals()` adds the Jenkins incrementals repository (`https://repo.jenkins-ci.org/incrementals/`).
// `jenkinsSnapshots()` adds the Jenkins snapshots repository (`https://repo.jenkins-ci.org/snapshots/`).
// These same shortcuts are available inside `publishing { repositories { } }` for configuring publish targets.

jenkinsPlugin {
    jenkinsVersion.set("2.492.3")
    pluginId.set("hello-world")
    displayName.set("Hello World")
    homePage.set(uri("https://github.com/jenkinsci/hello-world-plugin"))
}

dependencies {
    implementation("org.jenkins-ci.plugins:git:5.7.0")
}
```

The plugin archive defaults to the `jpi` extension.
Set `archiveExtension` if you need `hpi` instead.

```kotlin
jenkinsPlugin {
    archiveExtension.set("hpi")
}
```

## JPI2 Defaults

`jpi2` defaults Jenkins core to `2.492.3`.
`jpi2` defaults the Jenkins test harness to `2414.v185474555e66`.
`jpi2` defaults the localizer generator to `1.31`.
You can override those defaults in the `jenkinsPlugin` block or in `gradle.properties`.

```properties
jenkins.version=2.492.3
jenkins.testharness.version=2414.v185474555e66
jenkins.localizer.version=1.31
```

## Dependencies

Use standard Gradle dependency configurations such as `implementation`, `api`, `runtimeOnly`, and `testImplementation`.
Use Gradle feature variants for optional Jenkins plugin dependencies.
The plugin will package plain Java libraries into the plugin archive and treat Jenkins plugin coordinates as plugin dependencies.

## Common Tasks

- `./gradlew jpi` builds the plugin archive.
- `./gradlew server` starts Jenkins with the built plugin installed.
- `./gradlew hplRun` starts Jenkins with the current project wired in through HPL files for faster local iteration.
- `./gradlew testServer` verifies that the installed-plugin launch boots successfully and then shuts down.
- `./gradlew testHplRun` verifies that the HPL-based launch boots successfully and then shuts down.
- `./gradlew localizeMessages` generates Java sources from `Messages.properties` files under `src/main/resources`.
- `./gradlew generateGitVersion` writes a Git-derived version file for builds that use `versionSource.set(VersionSource.GIT)`.

## JPI2 Features

### Manifest generation

`jpi2` generates Jenkins manifest entries for both the `jar` and `jpi` artifacts.
`Support-Dynamic-Loading` is derived from the generated `@Extension` metadata.

### Localization

`jpi2` registers a `localizeMessages` task that scans `src/main/resources/**/Messages.properties`.
Generated sources are written to `build/generated-src/localizer` by default and are added to the main Java source set automatically.
Configure the task directly if you want a different output directory.

```kotlin
tasks.named<org.jenkinsci.gradle.plugins.jpi2.localization.LocalizationTask>("localizeMessages") {
    outputDir.set(layout.buildDirectory.dir("custom-localizer"))
}
```

### Version sources

By default, `jpi2` uses `project.version`.
Set `versionSource` to `FIXED` to publish a fixed string.
Set `versionSource` to `GIT` to derive the version from the Git history.

```kotlin
jenkinsPlugin {
    versionSource.set(org.jenkinsci.gradle.plugins.jpi2.VersionSource.GIT)
    gitVersion {
        allowDirty.set(true)
        versionFormat.set("%d.%s")
    }
}
```

### Publishing to Jenkins

`jpi2` provides a `publishToJenkins()` shortcut for the `publishing { repositories { } }` block.
It automatically selects the correct repository based on the project version:

- Release versions publish to `https://repo.jenkins-ci.org/releases/`.
- `-SNAPSHOT` versions publish to `https://repo.jenkins-ci.org/snapshots/`.
- Incrementals versions (matching `-rc<N>.<hash>`) publish to `https://repo.jenkins-ci.org/incrementals/`.

The repository uses Gradle `PasswordCredentials`.
Set `jenkinsPublishUsername` and `jenkinsPublishPassword` in `~/.gradle/gradle.properties` or as environment variables (`ORG_GRADLE_PROJECT_jenkinsPublishUsername` and `ORG_GRADLE_PROJECT_jenkinsPublishPassword`).

```kotlin
import org.jenkinsci.gradle.plugins.jpi2.publishToJenkins

publishing {
    repositories {
        publishToJenkins()
    }
}
```

In Groovy DSL, the import is not needed.

```groovy
publishing {
    repositories {
        publishToJenkins()
    }
}
```

### Publishing to a custom repository

To publish to a private or internal Maven repository, configure it directly in `publishing { repositories { } }` using standard Gradle APIs.

```kotlin
publishing {
    repositories {
        maven {
            name = "internal"
            url = uri("https://maven.example.com/releases")
            credentials {
                username = providers.gradleProperty("internalUsername").get()
                password = providers.gradleProperty("internalPassword").get()
            }
        }
    }
}
```

See the [Gradle publishing documentation](https://docs.gradle.org/current/userguide/publishing_maven.html#publishing_maven:repositories) for the full set of options including HTTP header credentials, AWS S3 repositories, and conditional repository selection.

### Running Jenkins locally

The `server` task listens on port `8080` by default.
Set `server.port` to change the HTTP port.

```shell
./gradlew server -Dserver.port=8090
```

You can also configure the task directly.

```kotlin
tasks.named<JavaExec>("server") {
    systemProperty("server.port", "8090")
}
```

Both `server` and `hplRun` use `${projectDir}/work` by default.
Set `jenkinsPlugin.workDir` to move that directory for normal development.
Set `jpi2.workDir` as a Gradle property when you need a one-off override.
The Gradle property takes precedence over the extension.

```kotlin
jenkinsPlugin {
    workDir = layout.projectDirectory.dir("custom-work")
}
```

```shell
./gradlew hplRun -Pjpi2.workDir=/tmp/jenkins-dev
```

To save disk space across worktrees, set `org.jenkinsci.gradle.jpi2.symlinkCachedPlugins=true` in the project's `gradle.properties`, or pass `-Porg.jenkinsci.gradle.jpi2.symlinkCachedPlugins=true` for one run.
`server` and `hplRun` stage cached dependency archives as symlinks, including archives in `GRADLE_RO_DEP_CACHE`.
Staging uses copies on Gradle versions before 8.3, when a link cannot be created, when the copy spec requests different permissions, or when the WAR bundles the same plugin and Jenkins may overwrite it at startup.
If the launch WAR cannot be resolved or inspected, staging copies all archives to protect the shared cache.
On Windows, symlink staging requires the account and filesystem to permit symbolic links; otherwise staging falls back to copies.
Remove a staged symlink before modifying or replacing the archive at that path.
Writing through the link can overwrite the shared Gradle cache entry.
Jenkins still extracts plugins into its own work directory.

To load all packaged plugins into memory instead of extracting them, set `org.jenkinsci.gradle.jpi2.inMemoryPlugins=true` in `gradle.properties`, or pass it with `-P`:

```shell
./gradlew server -Porg.jenkinsci.gradle.jpi2.inMemoryPlugins=true
```

The value can also select plugins by their manifest short names:

| Value | Plugins loaded in memory |
| --- | --- |
| `true` or `*` | All packaged plugins |
| `false` (default) | None; use the default strategy |
| `structs,cloudbees-folder` | Only the listed plugins |
| `*,!bouncycastle-api` | All except `bouncycastle-api` |
| `!bouncycastle-api` | All except `bouncycastle-api` |

Entries are comma-separated, with optional surrounding whitespace.
Plugin names are literal and case-sensitive; `*` is the only wildcard.
Exclusions take precedence regardless of order, and unselected plugins use the classic loader.
The selector applies to each plugin individually; dependencies are selected independently.
Quote selectors on the command line to protect `*` and `!` from shell expansion:

```shell
./gradlew server '-Porg.jenkinsci.gradle.jpi2.inMemoryPlugins=*,!bouncycastle-api'
```

This opt-in setting configures `server` and `hplRun` with `-Dhudson.PluginStrategy=hudson.InMemoryPluginStrategy`.
It passes the selection as `-Dhudson.InMemoryPluginStrategy.plugins=...`.
The nested builds launched by `testServer` and `testHplRun` inherit the setting.
It requires a Jenkins WAR containing `hudson.InMemoryPluginStrategy`, currently proposed in [Jenkins PR #28075](https://github.com/jenkinsci/jenkins/pull/28075).
The setting does not download or select a compatible WAR automatically.
Older Jenkins versions may log a warning and fall back to the classic strategy if the class is unavailable.
An explicit `hudson.PluginStrategy` system property configured on a launch task overrides this setting.

In-memory loading trades plugin extraction on disk for additional JVM heap usage.
HPL plugins and plugin directories still use the classic loader.
Exclude plugins that require filesystem paths to bundled files or nested JAR manifest `Class-Path` entries.
For example, `bouncycastle-api` currently requires a filesystem path to its bundled JARs.
Use a fresh work directory when comparing disk usage, since existing extracted files are not removed.
The setting can be combined with `org.jenkinsci.gradle.jpi2.symlinkCachedPlugins=true` to avoid copying cached archives and extracting the selected packaged plugins.

`testServer` and `testHplRun` always launch Jenkins with a temporary work directory so they can run safely in parallel.
Those temporary directories are deleted after the task finishes.
Set `jpi2.preserveTestWorkDir=true` if you want to keep them for debugging.

Each launch is a nested Gradle build plus a full Jenkins JVM, so running many at once (for example a multi-module build where every module has a `testServer` task) can saturate the machine and make Jenkins miss its startup timeout.
To avoid this, the plugin caps how many launches run concurrently across the whole build with a shared build service, independent of `--max-workers`, so the rest of the build keeps full parallelism.
The default cap scales with available processors (roughly one launch per three cores).
Override it with `-DtestServer.maxParallelLaunches`, which accepts either an absolute count (for example `3`) or a processor-relative value: `C` for all available processors, or `C/D` for one launch per `D` processors (for example `C/2` for a more aggressive cap, `C/4` for a more conservative one).
Prefer the `C/D` form when the setting is checked in or shared, so it keeps making sense on a machine with a different core count.
A launch that still times out is retried (`-DtestServer.maxAttempts=N`, default `2`), and the per-launch startup timeout is `-DtestServer.timeoutSeconds=N` (default `120`).

## Migration And Legacy Docs

Use [docs/migrating-to-jpi2.md](docs/migrating-to-jpi2.md) when moving an existing plugin from `org.jenkins-ci.jpi` to `org.jenkins-ci.jpi2`.
Use [docs/legacy-jpi.md](docs/legacy-jpi.md) when you need the older `jpi` plugin documentation for historical or maintenance work.
Release process notes still live in [RELEASING.md](RELEASING.md).
Historical release notes still live in [CHANGELOG.md](CHANGELOG.md).
