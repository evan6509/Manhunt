"""Release regression tests; GitHub mutations are simulated, never performed."""

import contextlib
import io
import json
import os
from pathlib import Path
import subprocess
import tempfile
import unittest
from unittest.mock import patch
from zipfile import ZipFile

from deployment_archive import REQUIRED_FILES, create_archive, verify_archive
from minecraft_target import target, targets
from package_release import stage
import publish_release
from release_version import parse_version, select_version
from verify_mod_jar import verify
from verify_release_assets import verify as verify_assets
from verify_velocity_jar import verify as verify_plugin


COMMIT = "a" * 40
OTHER_COMMIT = "b" * 40


def release(tag, target=OTHER_COMMIT, draft=False, prerelease=False):
    return dict(tag_name=tag, target_commitish=target, draft=draft, prerelease=prerelease,
                published_at=None if draft else "2026-10-13T18:51:57Z",
                html_url="https://example.invalid/release", assets=[])


class VersionTests(unittest.TestCase):
    def test_first_release_and_patch_increment(self):
        self.assertEqual(select_version([], COMMIT, {}, "1.0.0"), "1.0.0")
        self.assertEqual(select_version([release("v1.0.0")], COMMIT, {}, "1.0.0"), "1.0.1")

    def test_highest_version_not_api_order(self):
        releases = [release("v1.0.3"), release("v1.0.1"), release("v1.0.2")]
        self.assertEqual(select_version(releases, COMMIT, {}, "1.0.0"), "1.0.4")

    def test_higher_configured_version(self):
        self.assertEqual(select_version([release("v1.0.3")], COMMIT, {}, "2.0.0"), "2.0.0")

    def test_rerun_uses_tag_commit_not_mutable_branch(self):
        releases = [release("v1.0.0", "main"), release("v1.0.1")]
        self.assertEqual(select_version(releases, COMMIT, {"v1.0.0": COMMIT}, "1.0.0"), "1.0.0")
        self.assertEqual(select_version(releases, COMMIT, {}, "1.0.0"), "1.0.2")

    def test_draft_retry_and_reserved_versions(self):
        self.assertEqual(select_version([release("v1.0.0", COMMIT, draft=True)], COMMIT, {}, "1.0.0"), "1.0.0")
        self.assertEqual(select_version([release("v1.0.0", draft=True)], COMMIT, {}, "1.0.0"), "1.0.1")
        self.assertEqual(select_version([], COMMIT, {"v1.0.4": OTHER_COMMIT}, "1.0.0"), "1.0.5")

    def test_prereleases_and_unrelated_tags(self):
        releases = [release("v2.0.0-beta.1", prerelease=True), release("old-release"),
                    release("v2.0.0", prerelease=True)]
        self.assertEqual(select_version(releases, COMMIT, {}, "1.0.0"), "1.0.0")
        # A real tag still reserves its name even if its release is marked prerelease.
        self.assertEqual(select_version(releases, COMMIT, {"v2.0.0": OTHER_COMMIT}, "1.0.0"), "2.0.1")

    def test_wrong_tag_overrides_release_target(self):
        self.assertEqual(select_version([release("v1.0.0", COMMIT)], COMMIT,
                                        {"v1.0.0": OTHER_COMMIT}, "1.0.0"), "1.0.1")

    def test_invalid_versions(self):
        for value in ["1.0", "v1.0.0", "1.0.0-beta", "01.0.0", "1.0.0\n", "", "../1.0.0"]:
            with self.subTest(value=value), self.assertRaises(ValueError):
                parse_version(value)


def mod_metadata(minecraft, version):
    selected = target(minecraft)
    return dict(id="manhunt", version=f"{version}+mc{minecraft}",
                depends={"minecraft": minecraft, "java": ">=25",
                         "fabric-api": selected["fabric_minimum"], "fabricloader": selected["loader_minimum"]},
                mixins=["manhunt.mixins.json"])


class JarTests(unittest.TestCase):
    def fixture(self, folder, embedded=None, include_tests=False, minecraft="26.2", dependencies=None, omit=None):
        metadata = mod_metadata(minecraft, "1.0.1")
        jar = Path(folder) / f"manhunt-{metadata['version']}.jar"
        if embedded is not None:
            metadata["version"] = embedded
        if dependencies:
            metadata["depends"].update(dependencies)
        with ZipFile(jar, "w") as archive:
            archive.writestr("fabric.mod.json", json.dumps(metadata))
            for name in ["ManhuntMod", "MinecraftCompat", "ManhuntCommands", "ManhuntState", "ManhuntState$Hunt",
                         "ManhuntNetwork", "ManhuntNetwork$Config", "ManhuntNetwork$Bridge",
                         "ManhuntNetwork$DurableState", "ManhuntState$Completion",
                         "network/NetworkFiles$Phase", "network/NetworkFiles$Reservation",
                         "network/NetworkFiles$ResetRequest", "network/NetworkFiles$StartRequest", "network/NetworkFiles$Status",
                         "ManhuntService", "LinkedRotation", "network/RunnerSelection", "TrackingCompass", "LinkedHardcoreCompat", "ManhuntMixinPlugin",
                         "mixin/LinkedHardcoreDeathMixin", "mixin/LinkedHardcoreTransferMixin"]:
                if name == omit:
                    continue
                archive.writestr(f"com/evanchubbuck/manhunt/{name}.class", b"\xca\xfe\xba\xbe\x00\x00\x00\x45")
            archive.writestr("LICENSE", "MIT License test fixture")
            archive.writestr("manhunt.mixins.json", json.dumps(dict(
                plugin="com.evanchubbuck.manhunt.ManhuntMixinPlugin", mixins=[], required=True,
                injectors={"defaultRequire": 1})))
            archive.writestr("com/evanchubbuck/manhunt/network/NetworkFiles.class", b"\xca\xfe\xba\xbe\x00\x00\x00\x45")
            if include_tests:
                archive.writestr("com/evanchubbuck/manhunt/ManhuntGameTests.class", b"test fixture")
        return jar

    def test_missing_rotation_classes(self):
        for name in ("LinkedRotation", "network/RunnerSelection"):
            with tempfile.TemporaryDirectory() as folder:
                self.fixture(folder, omit=name)
                with self.assertRaisesRegex(ValueError, name):
                    verify(folder, "1.0.1")

    def test_installable_jar_and_sources_exclusion(self):
        with tempfile.TemporaryDirectory() as folder:
            jar = self.fixture(folder)
            (Path(folder) / "manhunt-1.0.1+mc26.2-sources.jar").write_bytes(b"sources fixture")
            self.assertEqual(verify(folder, "1.0.1")[0], jar)

    def test_wrong_embedded_version_and_accidental_tests(self):
        with tempfile.TemporaryDirectory() as folder:
            self.fixture(folder, embedded="1.0.0+mc26.2")
            with self.assertRaisesRegex(ValueError, "embedded version"):
                verify(folder, "1.0.1")
            self.fixture(folder, include_tests=True)
            with self.assertRaisesRegex(ValueError, "Test classes"):
                verify(folder, "1.0.1")

    def test_missing_or_multiple_installable_jars(self):
        with tempfile.TemporaryDirectory() as folder:
            with self.assertRaises(ValueError):
                verify(folder, "1.0.1")
            jar = self.fixture(folder)
            (Path(folder) / "unexpected.jar").write_bytes(jar.read_bytes())
            with self.assertRaises(ValueError):
                verify(folder, "1.0.1")
    def test_missing_integration_and_bundled_companion_are_rejected(self):
        for omitted in ["manhunt.mixins.json", "com/evanchubbuck/manhunt/mixin/LinkedHardcoreDeathMixin.class",
                        "com/evanchubbuck/manhunt/ManhuntNetwork.class",
                        "com/evanchubbuck/manhunt/ManhuntNetwork$Bridge.class",
                        *(f"com/evanchubbuck/manhunt/network/NetworkFiles${name}.class"
                          for name in ("Phase", "Reservation", "ResetRequest", "StartRequest", "Status"))]:
            with self.subTest(omitted=omitted), tempfile.TemporaryDirectory() as folder:
                jar = self.fixture(folder)
                with ZipFile(jar) as archive:
                    entries = {name: archive.read(name) for name in archive.namelist() if name != omitted}
                with ZipFile(jar, "w") as archive:
                    for name, data in entries.items():
                        archive.writestr(name, data)
                with self.assertRaisesRegex(ValueError, "Missing release files"):
                    verify(folder, "1.0.1")
        with tempfile.TemporaryDirectory() as folder:
            jar = self.fixture(folder)
            with ZipFile(jar, "a") as archive:
                archive.writestr("META-INF/jars/linkedhardcore.jar", b"companion")
            with self.assertRaisesRegex(ValueError, "must not be bundled"):
                verify(folder, "1.0.1")


class VelocityJarTests(unittest.TestCase):
    def fixture(self, folder, embedded="1.0.1+mc26.2", extra=None, main=None, missing=None):
        jar = Path(folder) / "manhunt-velocity-1.0.1+mc26.2.jar"
        metadata = dict(id="manhunt", version=embedded,
                        main=main or "com.evanchubbuck.manhunt.velocity.ManhuntVelocityPlugin")
        with ZipFile(jar, "w") as archive:
            archive.writestr("velocity-plugin.json", json.dumps(metadata))
            archive.writestr("LICENSE", "MIT License test fixture")
            for name in ["velocity/ManhuntVelocityPlugin", "network/NetworkFiles",
                         "network/NetworkFiles$Phase", "network/NetworkFiles$Reservation",
                         "network/NetworkFiles$ResetRequest", "network/NetworkFiles$StartRequest", "network/NetworkFiles$Status",
                         "velocity/RotationCoordinator", "network/RunnerSelection", "velocity/PluginConfig",
                         "velocity/PluginConfig$Backend", "velocity/ControllerStore", "velocity/ControllerStore$State",
                         "velocity/ControllerStore$Transition", "velocity/ControllerStore$RetiredWorld"]:
                if name == missing:
                    continue
                archive.writestr(f"com/evanchubbuck/manhunt/{name}.class", b"\xca\xfe\xba\xbe\x00\x00\x00\x45")
            if extra:
                archive.writestr(*extra)
        return jar

    def test_missing_selection(self):
        with tempfile.TemporaryDirectory() as folder:
            self.fixture(folder, missing="network/RunnerSelection")
            with self.assertRaisesRegex(ValueError, "RunnerSelection"):
                verify_plugin(folder, "1.0.1")

    def test_velocity_metadata_and_shared_class(self):
        with tempfile.TemporaryDirectory() as folder:
            jar = self.fixture(folder)
            (Path(folder) / "manhunt-velocity-1.0.1+mc26.2-sources.jar").write_bytes(b"sources")
            self.assertEqual(verify_plugin(folder, "1.0.1")[0], jar)

    def test_wrong_version_or_entrypoint_is_rejected(self):
        for options, message in [({"embedded": "1.0.0+mc26.2"}, "embedded version"),
                                 ({"main": "wrong.Main"}, "entrypoint")]:
            with self.subTest(options=options), tempfile.TemporaryDirectory() as folder:
                self.fixture(folder, **options)
                with self.assertRaisesRegex(ValueError, message):
                    verify_plugin(folder, "1.0.1")

    def test_dependencies_tests_and_old_bytecode_are_rejected(self):
        extras = [(("lib/dependency.jar", b"jar"), "Bundled dependency"),
                  (("com/velocitypowered/api/ProxyServer.class", b"\xca\xfe\xba\xbe\x00\x00\x00\x45"), "Shaded dependency"),
                  (("com/evanchubbuck/manhunt/PluginTests.class", b"test"), "test classes"),
                  (("com/evanchubbuck/manhunt/PluginTest.class", b"test"), "test classes"),
                  (("com/evanchubbuck/manhunt/Old.class", b"\xca\xfe\xba\xbe\x00\x00\x00\x41"), "Java 25")]
        for extra, message in extras:
            with self.subTest(extra=extra[0]), tempfile.TemporaryDirectory() as folder:
                self.fixture(folder, extra=extra)
                with self.assertRaisesRegex(ValueError, message):
                    verify_plugin(folder, "1.0.1")

    def test_missing_runtime_classes_are_rejected(self):
        for missing in ["network/NetworkFiles", "network/NetworkFiles$Phase", "network/NetworkFiles$Reservation",
                        "network/NetworkFiles$ResetRequest", "network/NetworkFiles$StartRequest", "network/NetworkFiles$Status",
                        "velocity/RotationCoordinator", "network/RunnerSelection",
                        "velocity/ControllerStore", "velocity/ControllerStore$Transition", "velocity/PluginConfig"]:
            with self.subTest(missing=missing), tempfile.TemporaryDirectory() as folder:
                self.fixture(folder, missing=missing)
                with self.assertRaisesRegex(ValueError, "Missing Velocity plugin files"):
                    verify_plugin(folder, "1.0.1")

    def test_missing_or_multiple_velocity_plugins(self):
        with tempfile.TemporaryDirectory() as folder:
            with self.assertRaisesRegex(ValueError, "Expected one Velocity plugin"):
                verify_plugin(folder, "1.0.1")
            jar = self.fixture(folder)
            (Path(folder) / "unexpected.jar").write_bytes(jar.read_bytes())
            with self.assertRaisesRegex(ValueError, "Expected one Velocity plugin"):
                verify_plugin(folder, "1.0.1")


class DeploymentArchiveTests(unittest.TestCase):
    def fixture(self, folder):
        root = Path(folder)
        for name in REQUIRED_FILES:
            path = root / name
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_text("EULA=false\n" if name == ".env.example" else "deployment source fixture\n")
        return root

    def test_rotation_sources_are_required(self):
        for name in ("src/main/java/com/evanchubbuck/manhunt/LinkedRotation.java",
                     "shared/src/main/java/com/evanchubbuck/manhunt/network/RunnerSelection.java"):
            with tempfile.TemporaryDirectory() as folder:
                root = self.fixture(folder)
                (root / name).unlink()
                with self.assertRaisesRegex(ValueError, "Missing Docker deployment sources"):
                    create_archive(root, root / "deployment.zip", "1.0.1")

    def test_version_and_executable_permissions_without_runtime_data(self):
        with tempfile.TemporaryDirectory() as folder:
            root = self.fixture(folder)
            for name in [".env", "docker/state.json", "docker/private.json", "world/level.dat",
                         "velocity-plugin/build/libs/private.jar", ".git/config"]:
                path = root / name
                path.parent.mkdir(parents=True, exist_ok=True)
                path.write_text("private runtime fixture")
            source = root / "src/main/java/com/evanchubbuck/manhunt/Extra.java"
            source.write_text("package test;")
            archive = create_archive(root, root / "deployment.zip", "1.0.1")
            with ZipFile(archive) as zipped:
                self.assertEqual(zipped.read("RELEASE_VERSION"), b"1.0.1\n")
                self.assertIn(b"MANHUNT_VERSION=1.0.1", zipped.read(".env.example"))
                self.assertIn(source.relative_to(root).as_posix(), zipped.namelist())
                for name in [".env", "docker/state.json", "docker/private.json", "world/level.dat",
                             "velocity-plugin/build/libs/private.jar", ".git/config"]:
                    self.assertNotIn(name, zipped.namelist())
                self.assertEqual((zipped.getinfo("gradlew").external_attr >> 16) & 0o777, 0o755)
                self.assertEqual((zipped.getinfo("docker/entrypoint.sh").external_attr >> 16) & 0o777, 0o755)

    def test_missing_sources_symlinks_and_wrong_version_are_rejected(self):
        with tempfile.TemporaryDirectory() as folder:
            root = self.fixture(folder)
            (root / "gradlew").unlink()
            with self.assertRaisesRegex(ValueError, "Missing Docker deployment sources"):
                create_archive(root, root / "deployment.zip", "1.0.1")
            (root / "gradlew").symlink_to(root / "README.md")
            with self.assertRaisesRegex(ValueError, "symlink"):
                create_archive(root, root / "deployment.zip", "1.0.1")
            (root / "gradlew").unlink()
            (root / "gradlew").write_text("wrapper")
            archive = create_archive(root, root / "deployment.zip", "1.0.1")
            with self.assertRaisesRegex(ValueError, "version does not match"):
                verify_archive(archive, "1.0.2")

    def test_unexpected_runtime_file_is_rejected(self):
        with tempfile.TemporaryDirectory() as folder:
            root = self.fixture(folder)
            archive = create_archive(root, root / "deployment.zip", "1.0.1")
            with ZipFile(archive, "a") as zipped:
                zipped.writestr(".env", "private fixture")
            with self.assertRaisesRegex(ValueError, "Unexpected file"):
                verify_archive(archive, "1.0.1")


class ReleaseAssetsTests(unittest.TestCase):
    def fixture(self, folder):
        root = DeploymentArchiveTests().fixture(folder)
        assets = root / "assets"
        assets.mkdir()
        for minecraft in targets():
            JarTests().fixture(assets, minecraft=minecraft)
        VelocityJarTests().fixture(assets)
        create_archive(root, assets / "manhunt-docker-1.0.1+mc26.2.zip", "1.0.1")
        return root, assets

    def test_combined_artifacts_and_missing_or_extra_plugin(self):
        with tempfile.TemporaryDirectory() as folder:
            _, assets = self.fixture(folder)
            self.assertEqual(len(verify_assets(assets, "1.0.1")[0]), 6)
            plugin = assets / "manhunt-velocity-1.0.1+mc26.2.jar"
            plugin.rename(assets / "unexpected.jar")
            with self.assertRaisesRegex(ValueError, "exact release assets"):
                verify_assets(assets, "1.0.1")
            (assets / "unexpected.jar").unlink()
            with self.assertRaisesRegex(ValueError, "exact release assets"):
                verify_assets(assets, "1.0.1")

    @patch.dict(os.environ, INCLUDE_SERVER_PLUGIN="true")
    def test_combined_release_verifies_server_alongside_every_fabric_target(self):
        with tempfile.TemporaryDirectory() as folder:
            _, assets = self.fixture(folder)
            with self.assertRaisesRegex(ValueError, "Missing server plugin"):
                verify_assets(assets, "1.0.1")
            server = assets / "manhunt-server.jar"
            with ZipFile(server, "w") as jar:
                jar.writestr("plugin.yml", "name: Manhunt\nmain: example.Plugin\nversion: '1.0.1'\n")
                jar.writestr("example/Plugin.class", b"fixture")
            files, metadata = verify_assets(assets, "1.0.1")
            self.assertEqual(list(metadata), targets())
            self.assertEqual(set(files), set(assets.iterdir()))
            self.assertEqual(len(files), 7)
            (assets / "manhunt-1.0.1+mc26.4.1.jar").unlink()
            with self.assertRaisesRegex(ValueError, "exact release assets"):
                verify_assets(assets, "1.0.1")

    def test_release_rejects_renamed_patch_jar(self):
        with tempfile.TemporaryDirectory() as folder:
            _, assets = self.fixture(folder)
            patch = assets / "manhunt-1.0.1+mc26.4.1.jar"
            (assets / "manhunt-1.0.1+mc26.4.jar").write_bytes(patch.read_bytes())
            with self.assertRaisesRegex(ValueError, "embedded version"):
                verify_assets(assets, "1.0.1")

    def test_staging_verifies_all_jars_and_deployment(self):
        with tempfile.TemporaryDirectory() as folder:
            root, assets = self.fixture(folder)
            for path in assets.glob("*.jar"):
                minecraft = path.stem.split("+mc")[1]
                if "velocity" in path.name:
                    directory = root / "velocity-plugin/build/libs"
                else:
                    directory = root / ("build/libs" if minecraft == "26.2" else f"build/{minecraft}/libs")
                directory.mkdir(parents=True, exist_ok=True)
                path.rename(directory / path.name)
            output = root / "build/release"
            self.assertEqual(len(stage(root, output, "1.0.1")), 6)
            self.assertEqual(len(verify_assets(output, "1.0.1")[0]), 6)
            with self.assertRaisesRegex(ValueError, "must be empty"):
                stage(root, output, "1.0.1")


class PublicationTests(unittest.TestCase):
    def run_publication(self, folder, existing=None, corrupt=False, api_failure=False, releases=(),
                        version="1.0.0", unexpected_download=False, published_override=None, server_plugin=False):
        directory = Path(folder)
        metadata = {mc: mod_metadata(mc, version) for mc in targets()}
        mods = [directory / f"manhunt-{version}+mc{mc}.jar" for mc in metadata]
        for mod in mods:
            mod.write_bytes(f"verified {mod.name}".encode())
        plugin = directory / f"manhunt-velocity-{version}+mc26.2.jar"
        plugin.write_bytes(b"verified velocity plugin fixture")
        deployment = directory / f"manhunt-docker-{version}+mc26.2.zip"
        deployment.write_bytes(b"verified docker deployment fixture")
        build_assets = [*mods, plugin, deployment]
        if server_plugin:
            server = directory / "manhunt-server.jar"
            server.write_bytes(b"verified server plugin fixture")
            build_assets.append(server)
        calls = []

        def fake_gh(*args):
            calls.append(args)
            if args[0] == "api" and "releases?" in args[1]:
                if api_failure:
                    raise subprocess.CalledProcessError(1, ["gh", *args])
                return json.dumps([([existing] if existing else []) + list(releases)])
            if args == ("api", f"repos/example/manhunt/releases/tags/v{version}"):
                published = release(f"v{version}", COMMIT)
                published["assets"] = [dict(name=asset.name, state="uploaded") for asset in
                                       [*build_assets, directory / "CHANGELOG.md", directory / "SHA256SUMS"]]
                published.update(published_override or {})
                return json.dumps(published)
            if args[0] == "api" and "generate-notes" in args[3]:
                return json.dumps(dict(body="## What's Changed\n- Test change in #1"))
            if args[:2] == ("release", "download"):
                downloaded = Path(args[args.index("--dir") + 1])
                for asset in [*build_assets, directory / "CHANGELOG.md", directory / "SHA256SUMS"]:
                    (downloaded / asset.name).write_bytes(asset.read_bytes())
                if corrupt:
                    asset = build_assets[corrupt - 1]
                    (downloaded / asset.name).write_bytes(b"corrupted download")
                if unexpected_download:
                    (downloaded / "unexpected.jar").write_bytes(b"unexpected download")
            return ""

        env = dict(MANHUNT_VERSION=version, RELEASE_TAG=f"v{version}",
                   GITHUB_REPOSITORY="example/manhunt", GITHUB_SHA=COMMIT)
        with patch.dict(os.environ, env, clear=True), patch("sys.argv", ["publish_release.py", folder]), \
                patch.object(publish_release, "verify", return_value=(build_assets, metadata)), \
                patch.object(publish_release, "commit_notes", return_value="- Direct commit change"), \
                patch.object(publish_release, "tag_commit", return_value=COMMIT if existing and not existing["draft"] else None), \
                patch.object(publish_release, "gh", side_effect=fake_gh), contextlib.redirect_stdout(io.StringIO()):
            try:
                publish_release.main()
            finally:
                self.calls = calls
        return calls

    def test_draft_download_verification_then_publication(self):
        with tempfile.TemporaryDirectory() as folder:
            calls = self.run_publication(folder)
            creation = next(call for call in calls if call[:2] == ("release", "create"))
            self.assertIn("--draft", creation)
            self.assertIn(COMMIT, creation)
            download = next(i for i, call in enumerate(calls) if call[:2] == ("release", "download"))
            publish = next(i for i, call in enumerate(calls) if "--draft=false" in call)
            self.assertLess(download, publish)
            self.assertGreater(calls.index(("api", "repos/example/manhunt/releases/tags/v1.0.0")), publish)
            self.assertIn("--latest", calls[publish])
            self.assertIn("Test change in #1", (Path(folder) / "CHANGELOG.md").read_text())
            self.assertIn("Manhunt 1.0.0 (Minecraft 26.2, 26.3, 26.4, 26.4.1)", creation)
            changelog = (Path(folder) / "CHANGELOG.md").read_text()
            for minecraft in targets():
                name = f"manhunt-1.0.0+mc{minecraft}.jar"
                line = next(line for line in changelog.splitlines() if name in line)
                self.assertIn(target(minecraft)["fabric_minimum"], line)
                self.assertIn(target(minecraft)["loader_minimum"], line)
                self.assertIn(name, " ".join(creation))
            self.assertIn("Direct commit change", (Path(folder) / "CHANGELOG.md").read_text())
            self.assertIn("SHA256SUMS", " ".join(creation))
            self.assertIn("manhunt-velocity-1.0.0+mc26.2.jar", " ".join(creation))
            self.assertIn("manhunt-docker-1.0.0+mc26.2.zip", " ".join(creation))
            checksums = (Path(folder) / "SHA256SUMS").read_text()
            self.assertEqual(len(checksums.splitlines()), 7)
            for minecraft in targets():
                self.assertIn(f"manhunt-1.0.0+mc{minecraft}.jar", checksums)
            self.assertIn("manhunt-velocity", checksums)
            self.assertIn("manhunt-docker", checksums)

    def test_publication_includes_server_without_displacing_velocity_or_docker(self):
        with tempfile.TemporaryDirectory() as folder:
            calls = self.run_publication(folder, server_plugin=True)
            creation = next(call for call in calls if call[:2] == ("release", "create"))
            notes = (Path(folder) / "CHANGELOG.md").read_text()
            sums = (Path(folder) / "SHA256SUMS").read_text()
            for name in ("manhunt-server.jar", "manhunt-velocity-1.0.0+mc26.2.jar", "manhunt-docker-1.0.0+mc26.2.zip"):
                self.assertIn(str(Path(folder) / name), creation)
                self.assertIn(name, notes)
                self.assertIn(name, sums)
            self.assertIn("Velocity plugin is `manhunt-velocity-", notes)
            self.assertIn("use `manhunt-docker-", notes)
            self.assertEqual(len(sums.splitlines()), 8)
            with self.assertRaisesRegex(ValueError, "differs from the build"):
                self.run_publication(folder, server_plugin=True, corrupt=7)
            self.assertFalse(any("--draft=false" in call for call in self.calls))

    def test_publication_requires_a_stable_release_and_all_uploaded_assets(self):
        for override in (dict(draft=True), dict(prerelease=True), dict(published_at=None),
                         dict(tag_name="v9.9.9"), dict(assets=[])):
            with self.subTest(override=override), tempfile.TemporaryDirectory() as folder:
                with self.assertRaisesRegex(ValueError, "published stable release|missing expected assets"):
                    self.run_publication(folder, published_override=override)
                self.assertEqual(sum("--draft=false" in call for call in self.calls), 1)

    def test_corrupt_download_is_not_published(self):
        for asset in range(1, 7):
            with self.subTest(asset=asset), tempfile.TemporaryDirectory() as folder:
                with self.assertRaisesRegex(ValueError, "differs from the build"):
                    self.run_publication(folder, corrupt=asset)
                self.assertFalse(any("--draft=false" in call for call in self.calls))

    def test_unexpected_downloaded_asset_is_not_published(self):
        with tempfile.TemporaryDirectory() as folder:
            with self.assertRaisesRegex(ValueError, "asset set"):
                self.run_publication(folder, unexpected_download=True)
            self.assertFalse(any("--draft=false" in call for call in self.calls))

    def test_api_failure_is_not_treated_as_missing_release(self):
        with tempfile.TemporaryDirectory() as folder:
            with self.assertRaises(subprocess.CalledProcessError):
                self.run_publication(folder, api_failure=True)
            self.assertFalse(any(call[0] == "release" for call in self.calls))

    def test_retry_resumes_only_a_matching_draft(self):
        with tempfile.TemporaryDirectory() as folder:
            calls = self.run_publication(folder, existing=release("v1.0.0", COMMIT, draft=True))
            self.assertFalse(any(call[:2] == ("release", "create") for call in calls))
            self.assertTrue(any(call[:2] == ("release", "upload") for call in calls))
            self.assertTrue(any("--draft=false" in call for call in calls))

    def test_older_draft_retry_does_not_replace_newer_latest_release(self):
        existing = release("v1.0.0", COMMIT, draft=True)
        newer = release("v1.0.1")
        self.assertEqual(select_version([existing, newer], COMMIT, {}, "1.0.0"), "1.0.0")
        with tempfile.TemporaryDirectory() as folder:
            calls = self.run_publication(folder, existing=existing, releases=[newer])
            publication = next(call for call in calls if "--draft=false" in call)
            self.assertIn("--latest=false", publication)

    def test_unpublished_and_prerelease_versions_do_not_block_latest(self):
        releases = [release("v1.0.1", draft=True), release("v2.0.0", prerelease=True),
                    release("v3.0.0-beta.1", prerelease=True), release("nightly")]
        with tempfile.TemporaryDirectory() as folder:
            calls = self.run_publication(folder, releases=releases)
            publication = next(call for call in calls if "--draft=false" in call)
            self.assertIn("--latest", publication)

    def test_latest_uses_numeric_version_order(self):
        for version, other_version, flag in [("1.0.9", "1.0.10", "--latest=false"),
                                             ("1.0.10", "1.0.9", "--latest")]:
            with self.subTest(version=version), tempfile.TemporaryDirectory() as folder:
                calls = self.run_publication(folder, releases=[release(f"v{other_version}")], version=version)
                publication = next(call for call in calls if "--draft=false" in call)
                self.assertIn(flag, publication)

    def test_published_rerun_does_not_modify_assets(self):
        existing = release("v1.0.0", COMMIT)
        existing["assets"] = [dict(name=name, state="uploaded") for name in
                              [*(f"manhunt-1.0.0+mc{mc}.jar" for mc in targets()), "manhunt-velocity-1.0.0+mc26.2.jar",
                               "manhunt-docker-1.0.0+mc26.2.zip", "CHANGELOG.md", "SHA256SUMS"]]
        with tempfile.TemporaryDirectory() as folder:
            calls = self.run_publication(folder, existing=existing, releases=[release("v1.0.1")])
            self.assertFalse(any(call[0] == "release" for call in calls))

    def test_published_release_missing_plugin_is_left_unchanged(self):
        existing = release("v1.0.0", COMMIT)
        existing["assets"] = [dict(name=name, state="uploaded") for name in
                              ["manhunt-1.0.0+mc26.2.jar", "CHANGELOG.md", "SHA256SUMS"]]
        with tempfile.TemporaryDirectory() as folder:
            with self.assertRaisesRegex(ValueError, "missing expected assets"):
                self.run_publication(folder, existing=existing)
            self.assertFalse(any(call[0] == "release" for call in self.calls))

    def test_conflicting_tag_or_mutable_draft_target_is_rejected(self):
        with self.assertRaises(ValueError):
            publish_release.validate_target(release("v1.0.0", COMMIT), OTHER_COMMIT, COMMIT)
        with self.assertRaises(ValueError):
            publish_release.validate_target(release("v1.0.0", "main", draft=True), None, COMMIT)

    def test_commit_notes_include_direct_changes_and_use_release_range(self):
        output = COMMIT + "\0Fix [CSV] logging\n" + OTHER_COMMIT + "\0Handle commas\n"
        with patch.object(publish_release.subprocess, "check_output", return_value=output) as log:
            notes = publish_release.commit_notes("v1.0.0", COMMIT, "example/manhunt")
            self.assertIn("refs/tags/v1.0.0.." + COMMIT, log.call_args.args[0])
            self.assertIn("Fix \\[CSV\\] logging", notes)
            self.assertIn("Handle commas", notes)
            self.assertIn("/commit/" + OTHER_COMMIT, notes)
            publish_release.commit_notes(None, COMMIT, "example/manhunt")
            self.assertEqual(log.call_args.args[0][-1], COMMIT)


if __name__ == "__main__":
    unittest.main()
