"""Vanilla transfers: every transfer target is its own origin, with its own trust and its own modpack."""
from __future__ import annotations

import copy
import shutil

from ..harness import TestCase
from . import (
    accept_certificate_and_confirm,
    scenario,
    start_through_restart,
    wait_for_client_file,
    wait_for_tls_fingerprint,
)

MARKER = "config/amp-transfer-marker.txt"


def _target(case: TestCase, name: str, marker: str, *, copy_of_source: bool):
    settings = copy.deepcopy(case.settings)
    settings.setdefault("server", {}).setdefault("properties", {})["accepts-transfers"] = "true"
    server = case.provider.create_server(case.target, settings, case.case_dir / name / "server", case.artifact)
    amp = server.server_dir / "automodpack"
    if copy_of_source:
        # A backup server: the source's generated modpack (same modpack id) and certificate.
        shutil.copytree(case.server.server_dir / "automodpack", amp, ignore=shutil.ignore_patterns("*.lock"))
    else:
        amp.mkdir(parents=True, exist_ok=True)
        shutil.copy2(case.server.server_dir / "automodpack" / "server.toml", amp / "server.toml")
    (server.server_dir / MARKER).parent.mkdir(parents=True, exist_ok=True)
    (server.server_dir / MARKER).write_text(marker, encoding="utf-8")
    return server


@scenario(
    "transfer",
    description="A transfer to a backup with the same modpack joins after trusting its new origin; a transfer to another modpack installs it",
    min_minecraft=(1, 20, 5),
)
def transfer(case: TestCase) -> None:
    timeouts = case.settings["timeouts"]
    backup = None
    other = None
    try:
        with case.step("start a source server, its backup and a server with another modpack"):
            case.configure_server(connection_mode="HOLEPUNCH")
            case.stage_server_file(MARKER, "source\n")
            case.server.start()
            case.server.wait_ready(timeout=float(timeouts["serverStartSeconds"]))
            backup = _target(case, "backup", "source\n", copy_of_source=True)
            other = _target(case, "other", "other\n", copy_of_source=False)
            backup.start()
            other.start()
            backup.wait_ready(timeout=float(timeouts["serverStartSeconds"]))
            other.wait_ready(timeout=float(timeouts["serverStartSeconds"]))

        client = case.client("default")
        with case.step("install from the source and join it"):
            client.start(fast_timers=case.fast_timers)
            bridge = client.wait_ready(timeout=float(timeouts["clientStartSeconds"]))
            bridge.connect(f"{case.server.host}:{case.server.game_port}")
            accept_certificate_and_confirm(case, bridge, check_layout=False)
            wait_for_client_file(client, MARKER, expected_text="source\n", timeout=120.0)
            client.stop(force=False)
            bridge, _ = start_through_restart(case, client)
            bridge.connect(f"{case.server.host}:{case.server.game_port}")
            bridge.wait_in_world(timeout=120.0)

        with case.step("a transfer to the backup trusts it as a new origin and joins with the same modpack"):
            res = case.server.rcon(f"transfer 127.0.0.1 {backup.game_port} amp_default")
            assert res.returncode == 0, f"RCON transfer failed: {res.output}"
            bridge.wait_until(lambda s: not s.get("inWorld"), timeout=60.0, use_gui=False, desc="leave the source")
            accept_certificate_and_confirm(case, bridge, check_layout=False, allow_new_origin=True)
            backup.wait_for_log(r"amp_default joined the game", timeout=120.0)
            bridge.wait_in_world(timeout=60.0)

        with case.step("a transfer to another modpack installs it"):
            res = backup.rcon(f"transfer 127.0.0.1 {other.game_port} amp_default")
            assert res.returncode == 0, f"RCON transfer failed: {res.output}"
            bridge.wait_until(lambda s: not s.get("inWorld"), timeout=60.0, use_gui=False, desc="leave the backup")
            accept_certificate_and_confirm(case, bridge, check_layout=False, fingerprint=wait_for_tls_fingerprint(case, server=other))
            wait_for_client_file(client, MARKER, expected_text="other\n", timeout=120.0)
            client.stop(force=False)
    finally:
        for server in (backup, other):
            if server is not None:
                server.stop(force=True)
