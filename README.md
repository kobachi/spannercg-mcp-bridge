# SpannerCG MCP Bridge

[![Twitter Follow](https://img.shields.io/badge/follow-%40JBPlatform-1DA1F2?logo=twitter)](https://twitter.com/JBPlatform)
[![Developers Forum](https://img.shields.io/badge/JetBrains%20Platform-Join-blue)][jb:forum]

## Overview

SpannerCG MCP Bridge (Unofficial) makes SpannerCG available as an MCP server for open
projects, allowing AI agents in IntelliJ IDEA, Android Studio, and other JetBrains IDEs
to search your codebase. Configure the Node.js path and SpannerCG installation directory
once. The plugin uses a local SQLite index and does not bundle SpannerCG.

In Settings > Tools > SpannerCG MCP, **Auto-detect** finds Node.js and the global
npm installation of SpannerCG. Installations made with `npm install --prefix` in
another directory can be entered manually. Use **Check Paths** to verify versions.

MCP settings files may contain line comments, block comments, and trailing commas.
Updates retain existing comments and create a `.spannercg-backup` of the previous file.

## Supported environments

The plugin is developed against the 2026.2.3 platform using the
`intellijIdea("2026.2.3")` target provided by the IntelliJ Platform Gradle Plugin.
Its MCP descriptor construction uses runtime reflection to support both 2026.2 and
2026.3 MCP APIs from a single plugin binary.
The IntelliJ Platform Gradle Plugin provides separate target helpers for products such
as Android Studio, but this project does not explicitly target or verify those products.

SpannerCG supports the following languages and formats:

TypeScript, JavaScript, ArkTS, Python, Go, Rust, Java, C#, VB.NET, PHP, Ruby, C, C++,
CUDA, Objective-C, Metal, Swift, Kotlin, Scala, Dart, Lua, Luau, R, Nix, Erlang, CFML,
COBOL, Solidity, Terraform/OpenTofu, Svelte, Vue, Astro, Liquid, and Pascal/Delphi.

## Plugin structure

A generated project contains the following content structure:

```
.
├── gradle
│   ├── wrapper/            Gradle Wrapper
│   ├── libs.versions.toml  Version catalog
├── src                     Plugin sources
│   └── main
│       ├── kotlin/          Kotlin production sources
│       └── resources/      Plugin resources
│           ├── META-INF/   Plugin configuration file and logo
│           └── messages/   Message bundles
├── .gitignore              Git ignoring rules
├── build.gradle.kts        Gradle build configuration
├── gradle.properties       Gradle configuration properties
├── gradlew                 *nix Gradle Wrapper script
├── gradlew.bat             Windows Gradle Wrapper script
├── README.md               This file
└── settings.gradle.kts     Gradle project settings
```

In addition to the configuration files, the most crucial part is the `src` directory, which contains our implementation
and the manifest for our plugin – [plugin.xml][file:plugin.xml].

## Build script

The [build.gradle.kts][file:build.gradle.kts] is the core of the project definition.
It applies three Gradle plugins:

| Plugin                            | Description                                                                      |
|-----------------------------------|----------------------------------------------------------------------------------|
| `org.jetbrains.kotlin.jvm`        | Adds Kotlin support                                                              |
| `org.jetbrains.intellij.platform` | The [IntelliJ Platform Gradle Plugin][docs:intellij-platform-gradle-plugin-docs] |

The `intellijPlatform` dependencies block selects the IDE to compile against:

```kotlin
intellijIdea("2026.2.3")
```

See [Target Versions][docs:target-version] for more information.

The `intellijPlatform` dependencies block also contains a dependency on the platform testing framework:

```kotlin
testFramework(TestFrameworkType.Platform)
```

See [Testing][docs:testing] for more information

Build the plugin distribution with the Gradle wrapper:

```shell
./gradlew buildPlugin
```

The ZIP file is written to `build/distributions/`. To create a locally signed ZIP,
provide the signing environment variables and run:

```shell
./gradlew signPlugin
```

`signPlugin` requires `CERTIFICATE_CHAIN`, `PRIVATE_KEY`, and `PRIVATE_KEY_PASSWORD`,
and writes the signed ZIP to `build/distributions/`.

| Variable               | Description                                                                                                |
|------------------------|------------------------------------------------------------------------------------------------------------|
| `CERTIFICATE_CHAIN`    | Plugin signing certificate chain ([docs](https://plugins.jetbrains.com/docs/intellij/plugin-signing.html)) |
| `PRIVATE_KEY`          | Plugin signing private key                                                                                 |
| `PRIVATE_KEY_PASSWORD` | Password for the private key                                                                               |

When using a Gradle Run Configuration, `CERTIFICATE_CHAIN` and `PRIVATE_KEY` must be
single-line Base64 values. In an MSYS2 terminal, encode the complete PEM files with:

```bash
export CERTIFICATE_CHAIN="$(base64 -w 0 chain.crt)"
export PRIVATE_KEY="$(base64 -w 0 private.pem)"
export PRIVATE_KEY_PASSWORD='your-private-key-password'

./gradlew signPlugin
```

## Plugin configuration file

The plugin configuration file is a [plugin.xml][file:plugin.xml] file located in the `src/main/resources/META-INF`
directory.
It provides general information about the plugin, its dependencies, extensions, and listeners.

You can read more about this file in the [Plugin Configuration File][docs:plugin.xml] section of our documentation.

### Plugin ID and name

Generated plugin ID and name may require adjustment.

These values are generated based on _Group ID_ and _Artifact ID_ provided in the IDE Plugin wizard.
It is recommended to review `<id>` and `<name>` elements in the plugin.xml file, and adjust them if needed.

Please note that Gradle properties `rootProject.name` and `project.group` don't need to match the `<id>` and `<name>`
elements.
There is no IntelliJ Platform-related reason they should as they serve different functions.

## Publishing the plugin

> [!TIP]
> Make sure to follow all guidelines listed in [Publishing a Plugin][docs:publishing] to follow all recommended and required steps.

Releasing a plugin to [JetBrains Marketplace](https://plugins.jetbrains.com) uses the
`publishPlugin` Gradle task provided by the
[intellij-platform-gradle-plugin][docs:intellij-platform-gradle-plugin-docs].

You can also upload the generated ZIP to the [JetBrains Plugin Repository](https://plugins.jetbrains.com/plugin/upload)
manually via UI.

[docs:plugin.xml]: https://plugins.jetbrains.com/docs/intellij/plugin-configuration-file.html?from=IJPluginReadmeFile
[docs:publishing]: https://plugins.jetbrains.com/docs/intellij/publishing-plugin.html?from=IJPluginReadmeFile
[docs:intellij-platform-gradle-plugin-docs]: https://plugins.jetbrains.com/docs/intellij/tools-intellij-platform-gradle-plugin.html?from=IJPluginReadmeFile
[docs:target-version]: https://plugins.jetbrains.com/docs/intellij/tools-intellij-platform-gradle-plugin-dependencies-extension.html?from=IJPluginReadmeFile#target-versions
[docs:testing]: https://plugins.jetbrains.com/docs/intellij/tools-intellij-platform-gradle-plugin-dependencies-extension.html?from=IJPluginReadmeFile#testing

[file:build.gradle.kts]: ./build.gradle.kts
[file:gradle.properties]: ./gradle.properties
[file:plugin.xml]: ./src/main/resources/META-INF/plugin.xml

[jb:forum]: https://platform.jetbrains.com/
