"""Validate the server edition when preparing or checking a combined release."""
import os
from pathlib import Path
from zipfile import ZipFile
from release_version import properties

FILENAME = "manhunt-server.jar"


def server_assets(directory, version=None):
    # Standalone Fabric packaging and historical releases use the original set.
    if os.environ.get("INCLUDE_SERVER_PLUGIN") != "true":
        return []
    path = Path(directory) / FILENAME
    if path.is_symlink() or not path.is_file():
        raise ValueError(f"Missing server plugin {path}")
    with ZipFile(path) as archive:
        descriptor = archive.read("plugin.yml").decode().splitlines()
        if archive.testzip() or "name: Manhunt" not in descriptor:
            raise ValueError(f"Invalid server plugin {path}")
        embedded, = [line.split(":", 1)[1].strip().strip("'\"") for line in descriptor if line.startswith("version:")]
        if embedded != (version or os.environ.get("MANHUNT_VERSION", properties()["mod_version"])):
            raise ValueError(f"Incorrect server plugin version in {path}")
        main, = [line.split(":", 1)[1].strip() for line in descriptor if line.startswith("main:")]
        if main.replace(".", "/") + ".class" not in archive.namelist():
            raise ValueError(f"Missing plugin entrypoint in {path}")
    return [path]
