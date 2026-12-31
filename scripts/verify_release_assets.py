#!/usr/bin/env python3
"""Verify the exact Fabric, plugin and Docker artifacts for a release."""

import os
from pathlib import Path
import sys

from deployment_archive import verify_archive
from minecraft_target import targets
from server_asset import server_assets
from release_version import parse_version, properties
from verify_mod_jar import verify as verify_mod
from verify_velocity_jar import verify as verify_velocity


def verify(directory, version=None):
    props = properties()
    version = version or os.environ.get("MANHUNT_VERSION", props["mod_version"])
    parse_version(version)
    full_version = f"{version}+mc{props['minecraft_version']}"
    directory = Path(directory)
    mod_names = {mc: f"manhunt-{version}+mc{mc}.jar" for mc in targets()}
    plugin_name = f"manhunt-velocity-{full_version}.jar"
    docker_name = f"manhunt-docker-{full_version}.zip"
    server = server_assets(directory, version)
    jars = {*mod_names.values(), plugin_name, *(jar.name for jar in server)}
    expected = {*jars, docker_name}
    present = {path.name for path in directory.iterdir()}
    if not expected <= present or present - expected - {"CHANGELOG.md", "SHA256SUMS"}:
        raise ValueError(f"Expected exact release assets {sorted(expected)}; found {sorted(present)}")
    mods = []
    metadata = {}
    for minecraft, name in mod_names.items():
        mod, info = verify_mod(directory, version, companion_jars=jars - {name}, minecraft=minecraft)
        mods.append(mod)
        metadata[minecraft] = info
    plugin, _ = verify_velocity(directory, version, companion_jars=jars - {plugin_name})
    deployment = verify_archive(directory / docker_name, version)
    return [*mods, plugin, deployment, *server], metadata


def main():
    assets, metadata = verify(sys.argv[1] if len(sys.argv) > 1 else "build/release")
    print("Verified " + ", ".join(info["version"] for info in metadata.values())
          + ": " + ", ".join(str(asset) for asset in assets))


if __name__ == "__main__":
    main()
