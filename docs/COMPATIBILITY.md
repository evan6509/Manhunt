# Fabric compatibility

Manhunt targets Minecraft Java 26.2, 26.3, 26.4 and 26.4.1. Each build declares
one exact Minecraft version in `fabric.mod.json`. The default build and Docker
backends use 26.2. The Velocity plugin retains its `+mc26.2` filename and
network protocol.

## Release inputs checked on 2026-12-27

[Mojang's version manifest](https://piston-meta.mojang.com/mc/game/version_manifest_v2.json)
identifies each target as a release requiring Java 25. The local client and
server JARs matched the checksums in the linked version metadata.

| Minecraft metadata | Server SHA-1 | Fabric API | Loader |
| --- | --- | --- | --- |
| [26.2](https://piston-meta.mojang.com/v1/packages/fee09fdb5a5345b3299abdf8c3bf3510ecbb145a/26.2.json) | `823e2250d24b3ddac457a60c92a6a941943fcd6a` | `0.154.2+26.2` | `0.19.3` |
| [26.3](https://piston-meta.mojang.com/v1/packages/8a56e718e635b6285e362744be29149f3402cc6c/26.3.json) | `33680f5f2ac32864d6d7cf5e56a705fdb3e05f4c` | `0.165.0+26.3` | `0.19.3` |
| [26.4](https://piston-meta.mojang.com/v1/packages/939140a66838424aa7b3e2e2457bdfba2577f29c/26.4.json) | `61082a6d523bb729ae1e775a0c3c74bdee576c27` | `0.169.4+26.4` | `0.20.1` |
| [26.4.1](https://piston-meta.mojang.com/v1/packages/2e78ccd27d8b41f8450ba452a9d47689ee544578/26.4.1.json) | `20079a472e74225dc17f924ae69eb7710b372f58` | `0.170.1+26.4.1` | `0.20.1` |

Fabric Meta lists stable Loader 0.20.1 for [26.4](https://meta.fabricmc.net/v2/versions/loader/26.4)
and [26.4.1](https://meta.fabricmc.net/v2/versions/loader/26.4.1).
The two new pins match the [Fabric Maven index](https://maven.fabricmc.net/net/fabricmc/fabric-api/fabric-api/maven-metadata.xml),
the [26.4 POM](https://maven.fabricmc.net/net/fabricmc/fabric-api/fabric-api/0.169.4+26.4/fabric-api-0.169.4+26.4.pom)
and the [26.4.1 POM](https://maven.fabricmc.net/net/fabricmc/fabric-api/fabric-api/0.170.1+26.4.1/fabric-api-0.170.1+26.4.1.pom).
Both API JARs matched Maven's SHA-1 files. Their embedded metadata requires
Minecraft `~26.4-`, Loader `>=0.20.0` and Java `>=25`. Manhunt declares the
tested Loader minimum and numeric Fabric API minimum for each exact target.

## Version differences

- Loom 1.17.14 failed to parse Mojang's LWJGL version `3.4.3-mojang`.
  [Loom 1.20.2](https://maven.fabricmc.net/net/fabricmc/fabric-loom/1.20.2/fabric-loom-1.20.2.module)
  supports it and requires Gradle 9.9 or later. The wrapper pins Gradle 9.9.4.
- Minecraft 26.2 uses the boolean overload of `ServerPlayer.drop`. The other
  targets share the 26.3 implementation with `Prediction.SERVER_ONLY`.
- Starting with 26.4, Minecraft converts permission predicates when building
  the command tree. Both operator commands use `Commands.hasPermission` with
  the same `COMMANDS_GAMEMASTER` requirement on all versions.
- GameTests use the server's Brigadier dispatcher on 26.2 and 26.3. The 26.4
  and 26.4.1 tests use `ParseBox` and execute the resulting context chain.
  This preserves command results and exceptions for the permission and
  persistence tests. Both adapters live in test-only source sets.

## Local verification

See the [build instructions](../README.md#build-and-verify) and
[release checks](RELEASES.md). Run the default clean first, then build the
other targets sequentially with a separate Gradle project cache per version.

Local checks used OpenJDK 25.0.5.1, `MANHUNT_VERSION=1.0.1` as a test version
and separate temporary worlds. Each row includes `minecraft:always_pass` in
both GameTest counts. The last column identifies the exact Linked Hardcore
0.1.0 Fabric JAR used in the integration suite by SHA-256.

| Minecraft | Standalone | Linked Hardcore | Companion SHA-256 |
| --- | --- | --- | --- |
| 26.2 | 34/34 | 24/24 | `17363c2724b23ed846b7756846512a13a130f814369f1e1fe24f0bdd22c0c4dc` |
| 26.3 | 34/34 | 24/24 | `0fc22e856df80b7a3f18304064e66b7df82c70b4869704c61235a8617c6eb1b5` |
| 26.4 | 34/34 | 24/24 | `7de4425e819bbfa7dbeef09baf836e4afaa689850a6aecbd6cdc3b348304d3f5` |
| 26.4.1 | 34/34 | 24/24 | `e8dfb3b6fa423c4719585662c3ac6dad174ec557e9ccf625d9d588ee4332ce1a` |

The 26.2 companion suite uses Fabric API `0.156.0+26.2`. Each other suite uses
the API listed above. Pass `-PlinkedHardcoreJar=<absolute-path>` to run it.
Reports are `gametest-results.xml` and `gametest-linked-hardcore-results.xml`
under `build/` for 26.2 or `build/<minecraft>/` for the other targets.

For 26.4 and 26.4.1, both suites also ran with the packaged Manhunt JAR via
`fabric-server-launch.jar` from Fabric Installer 2.0.1. Each test installation
used the matching Mojang server, Fabric API, Fabric GameTest module and a
separate test JAR. Both installed mods passed the same 34 standalone and
24 companion tests as the Gradle runs.

The release-version check selected `1.0.2` against the tags and releases
through `v1.0.1`. A clean local build at that test version passed all 34
standalone tests on each target, both under Gradle and with the staged
production JAR loaded through Fabric's server launcher. The workflow selects
the actual release version again when a commit reaches `main`.

The 41 release-helper tests, 23 Docker controller tests and 22 Velocity tests
passed. Local staging verified the four Fabric JARs, the Velocity JAR and the
26.2 Docker source ZIP. Removing any Fabric target or substituting the 26.4.1
JAR under the 26.4 filename caused verification to fail. Rebuilding the
extracted source ZIP reproduced the 26.2 Fabric and Velocity JARs byte for byte.

Docker Compose configuration passed with the standalone Compose CLI. Image
builds, connected players, deployed proxy rotation and publication of these
ports remain unverified.
