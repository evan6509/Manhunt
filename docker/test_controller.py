"""Filesystem fixtures for the reset controller; no Docker daemon is required."""

from pathlib import Path
import json
import os
import struct
import tempfile
import subprocess
import sys
import unittest
import uuid
from unittest.mock import patch

import controller


WORLD = "11111111-1111-4111-8111-111111111111"
OTHER_WORLD = "22222222-2222-4222-8222-222222222222"
RUN = "33333333-3333-4333-8333-333333333333"
OTHER_RUN = "44444444-4444-4444-8444-444444444444"
BOOT = "55555555-5555-4555-8555-555555555555"
RUNNER = "66666666-6666-4666-8666-666666666666"
NOW = 1_800_000_000


def encoded(identity):
    return list(struct.unpack(">4i", uuid.UUID(identity).bytes))


class ResetFixtures(unittest.TestCase):
    def setUp(self):
        self.temporary = tempfile.TemporaryDirectory()
        # On macOS /tmp and /var are symlink aliases. Use their real paths.
        self.root = Path(self.temporary.name).resolve()
        self.backend = controller.ResetController(self.root, "a", clock=lambda: NOW)
        self.world = self.backend.data_dir / "world"
        self.world.mkdir()
        (self.world / "level.dat").write_bytes(b"world generation one")
        for name in ("ops.json", "whitelist.json"):
            (self.backend.data_dir / name).write_text("[]")
        self.config = self.backend.data_dir / "config"
        self.config.mkdir()
        (self.config / "operator-setting.txt").write_text("preserve this setting")
        (self.backend.data_dir / "server.properties").write_text(
            "level-seed=old-seed\nlevel-name=world\nmax-players=12\n")
        self.request = {"schemaVersion": 1, "worldId": WORLD, "runId": RUN}
        self.status = {"schemaVersion": 1, "serverId": "a", "worldId": WORLD,
                       "bootId": BOOT, "phase": "RESETTING", "runId": RUN,
                       "runnerId": RUNNER, "runnerName": "Runner", "outcome": "RUNNER_DIED",
                       "playerCount": 0, "updatedAt": NOW * 1000}
        self.checkpoint = self.world / "manhunt-network.json"
        self.completion = {"run_id": encoded(RUN), "runner_id": encoded(RUNNER),
                           "runner_name": "Runner", "outcome": "RUNNER_DIED"}
        self.state = {"world_id": encoded(WORLD), "completed_run": self.completion}
        self.write_checkpoint()

    def write_checkpoint(self, **changes):
        self.checkpoint.write_text(json.dumps({"schemaVersion": 1, "state": self.state | changes}))

    def test_boot_checks_actual_world_even_after_prepare(self):
        for journal in (False, True):
            for invalid in (None, {"world_id": list(struct.unpack(">4i", uuid.UUID(OTHER_WORLD).bytes))},
                            {"hunt": {}}, {"completed_run": {}}, {"world_id": [True, 0, 0, 0]},
                            {"completed_run": self.state["completed_run"] | {"run_id": self.state["world_id"]}}):
                with self.subTest(journal=journal, invalid=invalid):
                    self.backend.journal_file.unlink(missing_ok=True)
                    self.write_mailbox()
                    self.checkpoint.write_text(json.dumps({"schemaVersion": 1, "state": self.state}))
                    if journal:
                        self.backend.prepare()
                        self.backend.request_file.unlink()
                        self.backend.status_file.unlink()
                    if invalid is None:
                        self.checkpoint.unlink()
                    else:
                        self.checkpoint.write_text(json.dumps({"schemaVersion": 1, "state": self.state | invalid}))
                    with self.assertRaises(controller.UnsafeReset):
                        self.backend.recover(process_alive=False)
                    self.assert_preserved()

    def tearDown(self):
        self.temporary.cleanup()

    def write_mailbox(self, request=None, status=None):
        self.backend.request_file.write_text(json.dumps(request or self.request))
        self.backend.status_file.write_text(json.dumps(status or self.status))

    def assert_preserved(self):
        self.assertEqual(b"world generation one", (self.world / "level.dat").read_bytes())
        self.assertFalse((self.backend.data_dir / "archive" / ("world-" + WORLD)).exists())

    def test_exact_ack_archives_only_world_and_clears_generation_mailboxes(self):
        self.write_mailbox()
        (self.backend.network_dir / "start.request.json").write_text("{}")
        (self.backend.network_dir / "reservation.json").write_text("{}")
        transaction = self.backend.prepare()
        self.assert_preserved()
        self.assertTrue(self.backend.finish(transaction, process_alive=False))
        archive = self.backend.data_dir / "archive" / ("world-" + WORLD)
        self.assertEqual(b"world generation one", (archive / "level.dat").read_bytes())
        self.assertFalse(self.world.exists())
        self.assertEqual("[]", (self.backend.data_dir / "ops.json").read_text())
        self.assertEqual("[]", (self.backend.data_dir / "whitelist.json").read_text())
        self.assertEqual("preserve this setting", (self.config / "operator-setting.txt").read_text())
        properties = (self.backend.data_dir / "server.properties").read_text()
        self.assertIn("level-seed=\n", properties)
        self.assertIn("max-players=12\n", properties)
        for name in ("status.json", "reset.request.json", "reset.transaction.json",
                     "start.request.json", "reservation.json"):
            self.assertFalse((self.backend.network_dir / name).exists())

    def test_no_request_preserves_world_on_restart(self):
        self.backend.status_file.write_text(json.dumps(self.status))
        self.assertFalse(self.backend.recover(process_alive=False))
        self.assert_preserved()

    def test_restored_world_blocks_boot_reset_with_or_without_journal(self):
        for journal in (False, True):
            with self.subTest(journal=journal), tempfile.TemporaryDirectory() as folder:
                backend = controller.ResetController(Path(folder).resolve(), "a", clock=lambda: NOW)
                world = backend.data_dir / "world"
                world.mkdir()
                checkpoint = world / self.checkpoint.name
                checkpoint.write_bytes(self.checkpoint.read_bytes())
                backend.request_file.write_text(json.dumps(self.request))
                backend.status_file.write_text(json.dumps(self.status))
                if journal:
                    backend.prepare()
                restored = json.loads(checkpoint.read_text())
                restored["state"]["world_id"] = encoded(OTHER_WORLD)
                checkpoint.write_text(json.dumps(restored))
                with self.assertRaises(controller.UnsafeReset):
                    backend.recover(process_alive=False)
                self.assertEqual(json.loads(checkpoint.read_text()), restored)
                self.assertEqual(backend.journal_file.exists(), journal)
                self.assertTrue(backend.request_file.exists())
                self.assertFalse((backend.data_dir / "archive" / ("world-" + WORLD)).exists())

    def test_wrong_or_incomplete_world_checkpoint_cannot_authorize_shutdown(self):
        self.write_mailbox()
        for change in ({"world_id": encoded(OTHER_WORLD)}, {"hunt": {}}, {"completed_run": None},
                       {"completed_run": self.completion | {"run_id": encoded(OTHER_RUN)}},
                       {"world_id": [True, 0, 1, 2]}, {"world_id": [1 << 31, 0, 1, 2]},
                       {"linked_transfer_pending": True}, {"pending_linked_start": {}}):
            with self.subTest(change=change):
                self.write_checkpoint(**change)
                with self.assertRaises(controller.UnsafeReset):
                    self.backend.prepare()
                self.assertFalse(self.backend.journal_file.exists())
                self.assert_preserved()
        self.checkpoint.unlink()
        with self.assertRaises(controller.UnsafeReset):
            self.backend.prepare()
        self.assert_preserved()

    def test_checkpoint_rechecked_after_shutdown(self):
        self.write_mailbox()
        transaction = self.backend.prepare()
        self.write_checkpoint(completed_run=self.completion | {"run_id": encoded(OTHER_RUN)})
        with self.assertRaises(controller.UnsafeReset):
            self.backend.finish(transaction, process_alive=False)
        self.assertTrue(self.backend.journal_file.exists())
        self.assert_preserved()

    def test_managed_backend_never_pauses_when_empty(self):
        path = self.backend.data_dir / "server.properties"
        path.unlink()
        controller.configure_backend(self.backend.data_dir)
        self.assertIn("pause-when-empty-seconds=0", path.read_text().splitlines())
        path.write_text("pause-when-empty-seconds=60\nmax-players=7\npause-when-empty-seconds 30\n")
        controller.configure_backend(self.backend.data_dir)
        controller.configure_backend(self.backend.data_dir)
        self.assertEqual(1, path.read_text().count("pause-when-empty-seconds"))
        self.assertIn("pause-when-empty-seconds=0", path.read_text().splitlines())
        self.assertIn("max-players=7", path.read_text().splitlines())

    def test_request_without_ack_never_resets(self):
        self.backend.request_file.write_text(json.dumps(self.request))
        with self.assertRaises(controller.UnsafeReset):
            self.backend.recover(process_alive=False)
        self.assert_preserved()

    def test_rejects_each_mismatching_or_malformed_ack(self):
        changes = [{"phase": "RUNNING"}, {"phase": "COMPLETED"}, {"playerCount": 1},
                   {"playerCount": False}, {"worldId": OTHER_WORLD}, {"runId": OTHER_RUN},
                   {"serverId": "b"}, {"schemaVersion": 2}, {"schemaVersion": True},
                   {"bootId": None}, {"runnerId": None}, {"runnerName": None},
                   {"outcome": None}, {"updatedAt": NOW * 1000 - 5001},
                   {"updatedAt": NOW * 1000 + 5001}, {"updatedAt": "now"}]
        for change in changes:
            with self.subTest(change=change):
                self.write_mailbox(status=self.status | change)
                with self.assertRaises(controller.UnsafeReset):
                    self.backend.prepare()
                self.assert_preserved()
                self.assertFalse(self.backend.journal_file.exists())

    def test_rejects_malformed_requests(self):
        for content in ("null", "[]", "{", '{"schemaVersion":1,"schemaVersion":1}',
                        json.dumps(self.request | {"worldId": "../../world"}),
                        json.dumps(self.request | {"runId": None})):
            with self.subTest(content=content):
                self.write_mailbox()
                self.backend.request_file.write_text(content)
                with self.assertRaises(controller.UnsafeReset):
                    self.backend.prepare()
                self.assert_preserved()

    def test_live_jvm_blocks_archive(self):
        self.write_mailbox()
        transaction = self.backend.prepare()
        with self.assertRaises(controller.UnsafeReset):
            self.backend.finish(transaction, process_alive=True)
        self.assert_preserved()

    def test_new_generation_after_ack_blocks_archive(self):
        self.write_mailbox()
        transaction = self.backend.prepare()
        self.backend.status_file.write_text(json.dumps(self.status | {"worldId": OTHER_WORLD}))
        with self.assertRaises(controller.UnsafeReset):
            self.backend.finish(transaction, process_alive=False)
        self.assert_preserved()

    def test_changed_boot_or_result_after_ack_blocks_archive(self):
        self.write_mailbox()
        transaction = self.backend.prepare()
        for change in ({"bootId": OTHER_WORLD}, {"runnerId": OTHER_WORLD},
                       {"runnerName": "Other"}, {"outcome": "stopped"}):
            with self.subTest(change=change):
                self.backend.status_file.write_text(json.dumps(self.status | change))
                with self.assertRaises(controller.UnsafeReset):
                    self.backend.finish(transaction, process_alive=False)
                self.assert_preserved()

    def test_request_replaced_after_ack_blocks_archive(self):
        self.write_mailbox()
        transaction = self.backend.prepare()
        self.backend.request_file.write_text(json.dumps(self.request | {"runId": OTHER_RUN}))
        with self.assertRaises(controller.UnsafeReset):
            self.backend.finish(transaction, process_alive=False)
        self.assert_preserved()

    def test_boot_recovers_old_exact_ack_without_a_live_jvm(self):
        self.write_mailbox(status=self.status | {"updatedAt": NOW * 1000 - 60_000})
        self.assertTrue(self.backend.recover(process_alive=False))
        self.assertFalse(self.world.exists())
        self.assertTrue((self.backend.data_dir / "archive" / ("world-" + WORLD)).is_dir())

    def test_boot_recovery_rejects_live_jvm(self):
        self.write_mailbox()
        with self.assertRaises(controller.UnsafeReset):
            self.backend.recover(process_alive=True)
        self.assert_preserved()

    def test_boot_recovers_after_ack_journal_before_rename(self):
        self.write_mailbox()
        self.backend.prepare()
        self.assertTrue(self.backend.recover(process_alive=False))
        self.assertFalse(self.world.exists())

    def test_boot_recovers_after_rename_before_cleanup(self):
        self.write_mailbox()
        self.backend.prepare()
        archive_dir = self.backend.data_dir / "archive"
        archive_dir.mkdir()
        self.world.rename(archive_dir / ("world-" + WORLD))
        self.assertTrue(self.backend.recover(process_alive=False))
        self.assertFalse(self.backend.journal_file.exists())
        self.assertFalse(self.backend.recover(process_alive=False))

    def test_boot_recovers_after_mailbox_cleanup_before_journal_cleanup(self):
        self.write_mailbox()
        self.backend.prepare()
        archive_dir = self.backend.data_dir / "archive"
        archive_dir.mkdir()
        self.world.rename(archive_dir / ("world-" + WORLD))
        self.backend.request_file.unlink()
        self.backend.status_file.unlink()
        self.assertTrue(self.backend.recover(process_alive=False))
        self.assertFalse(self.backend.journal_file.exists())

    def test_existing_archive_cannot_be_overwritten(self):
        self.write_mailbox()
        archive = self.backend.data_dir / "archive" / ("world-" + WORLD)
        archive.mkdir(parents=True)
        (archive / "level.dat").write_bytes(b"previous archive")
        with self.assertRaises(controller.UnsafeReset):
            self.backend.prepare()
        self.assertEqual(b"previous archive", (archive / "level.dat").read_bytes())
        self.assertEqual(b"world generation one", (self.world / "level.dat").read_bytes())

    def test_archive_and_world_present_during_recovery_is_ambiguous(self):
        self.write_mailbox()
        self.backend.prepare()
        (self.backend.data_dir / "archive" / ("world-" + WORLD)).mkdir(parents=True)
        with self.assertRaises(controller.UnsafeReset):
            self.backend.recover(process_alive=False)
        self.assertTrue(self.world.exists())

    def test_world_symlink_cannot_be_followed(self):
        self.write_mailbox()
        self.world.rename(self.backend.data_dir / "original-world")
        external = self.root / "external-world"
        external.mkdir()
        (external / "level.dat").write_bytes(b"external")
        self.world.symlink_to(external, target_is_directory=True)
        with self.assertRaises(controller.UnsafeReset):
            self.backend.prepare()
        self.assertEqual(b"external", (external / "level.dat").read_bytes())

    def test_archive_symlink_cannot_be_followed(self):
        self.write_mailbox()
        external = self.root / "external-archive"
        external.mkdir()
        (self.backend.data_dir / "archive").symlink_to(external, target_is_directory=True)
        with self.assertRaises(controller.UnsafeReset):
            self.backend.prepare()
        self.assert_preserved()

    def test_mailbox_symlink_is_rejected(self):
        self.write_mailbox()
        external = self.root / "external-request.json"
        external.write_text(json.dumps(self.request))
        self.backend.request_file.unlink()
        self.backend.request_file.symlink_to(external)
        with self.assertRaises(controller.UnsafeReset):
            self.backend.prepare()
        self.assert_preserved()

    def test_server_id_rejects_path_traversal(self):
        for server_id in ("../a", "a/b", "a\\b", "try", "A", ""):
            with self.subTest(server_id=server_id):
                with self.assertRaises(controller.UnsafeReset):
                    controller.ResetController(self.root, server_id)

    def test_empty_backends_keep_ticking(self):
        path = self.backend.data_dir / "server.properties"
        path.write_text("pause-when-empty-seconds=60\npause-when-empty-seconds 60\n")
        controller.update_properties(self.backend.data_dir, controller.BACKEND_PROPERTIES)
        self.assertEqual(["pause-when-empty-seconds=0"], [line for line in path.read_text().splitlines()
                                                        if line.startswith("pause-when-empty-seconds")])

    def test_property_updates_preserve_operator_settings(self):
        path = self.backend.data_dir / "server.properties"
        path.write_text("# settings\nonline-mode=true\nonline-mode: true\nserver-port 25566\n"
                        "level-name=custom\nlevel-seed=42\nmax-players=12\n")
        controller.update_properties(self.backend.data_dir, {"online-mode": "false",
                                     "server-port": "25565", "level-name": "world"})
        result = path.read_text()
        self.assertEqual(1, result.count("online-mode"))
        self.assertEqual(1, result.count("server-port"))
        self.assertIn("max-players=12", result)
        self.assertIn("level-seed=42", result)


class EnvironmentFixtures(unittest.TestCase):
    def test_process_shutdown_waits_for_actual_exit(self):
        process = subprocess.Popen([sys.executable, "-c", "import time; time.sleep(60)"])
        try:
            self.assertIsNone(process.poll())
            controller.stop_process(process)
            self.assertIsNotNone(process.poll())
        finally:
            if process.poll() is None:
                process.kill()
                process.wait()

    def test_explicit_eula_and_private_secret_required(self):
        for environment in ({}, {"EULA": "true"},
                            {"EULA": "false", "FORWARDING_SECRET": "a" * 64},
                            {"EULA": "true", "FORWARDING_SECRET": "replace-with-a-private-random-secret"},
                            {"EULA": "true", "FORWARDING_SECRET": "linkedhardcore-dev-secret-change-me"},
                            {"EULA": "true", "FORWARDING_SECRET": "a" * 64, "MC_MEMORY": "3G -bad"}):
            with self.subTest(environment=environment), patch.dict(os.environ, environment, clear=True):
                with self.assertRaises(ValueError):
                    controller.validate_environment()
        with patch.dict(os.environ, {"EULA": "true", "FORWARDING_SECRET": "a" * 64,
                                     "MC_MEMORY": "512M"}, clear=True):
            self.assertEqual(("a" * 64, "512M"), controller.validate_environment())


if __name__ == "__main__":
    unittest.main()
