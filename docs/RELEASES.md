# Building and releases

Work on `codex/development` and review a pull request into `main`. A successful
push to `main` builds, tests, and publishes the next patch release. Development
pushes, pull requests, and manual workflow runs build and test without publishing.
Version selection and publication share one serialized workflow queue.

Each release contains:

- `manhunt-<version>+mc26.2.jar`: the Fabric 26.2 server mod.
- `manhunt-<version>+mc26.3.jar`: the Fabric 26.3 server mod (API >=0.165.0).
- `manhunt-<version>+mc26.4.jar` for Fabric 26.4 with API >=0.169.4 and Loader >=0.20.1.
- `manhunt-<version>+mc26.4.1.jar` for Fabric 26.4.1 with API >=0.170.1 and Loader >=0.20.1.
- `manhunt-velocity-<version>+mc26.2.jar`: the Velocity proxy plugin, requiring Java 25.
- `manhunt-server.jar` for [standalone Spigot, Paper, Purpur and Folia servers](../server-plugin/README.md) on 26.2 and 26.3.
- `manhunt-docker-<version>+mc26.2.zip`: source, Gradle wrapper, and Docker deployment setup.
- `CHANGELOG.md`: GitHub pull request notes, direct commits, and installation instructions.
- `SHA256SUMS`: hashes of the six JARs, deployment ZIP, and changelog.

For a single server, install the Fabric JAR alongside Fabric API in `mods`.
For fresh worlds after each run, extract the Docker ZIP, copy `.env.example` to
`.env`, accept the Minecraft EULA and set a private forwarding secret there,
and follow [DOCKER.md](DOCKER.md).
The ZIP sets `MANHUNT_VERSION` in its example environment to the selected release
version; `RELEASE_VERSION` also records it. The plugin and mod must match versions.

The source ZIP includes only deployment files and source/build instructions from
an explicit allowlist. Runtime `.env`, private configuration, worlds, Gradle
caches, build output, and Git history are excluded. `gradlew` and the Docker
entrypoint retain executable permissions.

Local release checks, using Java 25:

```sh
python3 -m unittest discover -s scripts -p 'test_*.py' -v
python3 -m unittest discover -s docker -p 'test_*.py' -v
EULA=false FORWARDING_SECRET=local-config-validation-only docker compose config --quiet
export JAVA_HOME=/path/to/jdk-25
export MANHUNT_VERSION=1.0.1
./gradlew --no-daemon --max-workers=1 --project-cache-dir .gradle/26.2 clean build runGametest
python3 scripts/verify_mod_jar.py
for mc in 26.3 26.4 26.4.1; do
  ./gradlew --no-daemon --max-workers=1 --project-cache-dir ".gradle/$mc" "-Pminecraft_version=$mc" build runGametest || exit 1
  python3 scripts/verify_mod_jar.py "build/$mc/libs" "$mc" || exit 1
done
python3 scripts/verify_velocity_jar.py
python3 scripts/package_release.py
python3 scripts/verify_release_assets.py
./gradlew -p server-plugin --no-daemon --max-workers=1 clean build
cp "server-plugin/build/libs/manhunt-server-$MANHUNT_VERSION.jar" build/release/manhunt-server.jar
INCLUDE_SERVER_PLUGIN=true python3 scripts/verify_release_assets.py
```

Build the targets sequentially, starting with the 26.2 clean because it removes
all build output. Velocity keeps its established `+mc26.2` filename and protocol.
The Docker ZIP and image remain pinned to 26.2. Staging verifies all four Fabric
JARs against their exact target, version, API and Loader requirements.

Staging requires an empty `build/release`; a clean Gradle build removes previous
staging output. The workflow builds the server plugin in its own job. After
download it verifies the combined set, including the version and entrypoint
in `manhunt-server.jar`. Publication requires successful standalone builds,
all four active and inactive Linked Hardcore suites, and server plugin tests.
Publication first creates an unpublished draft, verifies every downloaded asset
against the build, and only then publishes. The workflow reads the release back
by tag and checks that GitHub reports a published stable release with every
expected file uploaded. Retries can resume a matching draft. An already
published release keeps its version and assets. Resuming an older draft
preserves a newer release's Latest marker.

Local builds and automated tests do not demonstrate a live proxy migration,
connected-player gameplay, or a GitHub publication. Check those surfaces
separately before claiming them verified.
