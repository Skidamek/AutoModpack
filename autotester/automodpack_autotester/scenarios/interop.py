"""Sync between the current jar and a real rc.12, one on each side: rc.8 to rc.12 ignore what newer heads add."""
from __future__ import annotations

import json
from pathlib import Path

from ..harness import TestCase
from . import (
    accept_certificate_and_confirm,
    rcon_generate,
    scenario,
    start_through_restart,
    wait_for_client_file,
)
from .upgrade import legacy_autotest_jar

_TAG = "v5.0.0-rc.12"
_MARKER = "config/amp-interop/marker.txt"


def _head(client) -> dict:
    """The head the client keeps exactly as the server sent it."""
    heads = list((client.game_dir / "automodpack" / "client" / "history").glob("*/head.json"))
    assert len(heads) == 1, f"expected one synced pack, found {heads}"
    return json.loads(heads[0].read_text(encoding="utf-8"))


def _sync(case: TestCase, server_jar: Path, client_jar: Path, *, hashes: bool) -> None:
    timeouts = case.settings["timeouts"]
    case.use_server_artifact(server_jar)
    client = case.client("default")
    client.artifact = client_jar

    with case.step("install the pack on a first join"):
        case.configure_server(connection_mode="HOLEPUNCH")
        case.stage_server_file(_MARKER, "v1\n")
        case.stage_server_mod("amp-interop-mod.jar", {"modId": "amp_interop_mod", "version": "1.0.0", "marker": "interop"})
        case.server.start()
        client.start(fast_timers=case.fast_timers)
        case.server.wait_ready(timeout=float(timeouts["serverStartSeconds"]))
        bridge = client.wait_ready(timeout=float(timeouts["clientStartSeconds"]))
        bridge.connect(f"{case.server.host}:{case.server.game_port}")
        accept_certificate_and_confirm(case, bridge, check_layout=False)
        wait_for_client_file(client, _MARKER, expected_text="v1\n", timeout=120.0)
        client.stop(force=False)
        assert ("sha512" in _head(client)) == hashes, "the wrong build served this pack"

    with case.step("take the next version at launch"):
        case.stage_server_file(_MARKER, "v2\n")
        rcon_generate(case)
        start_through_restart(case, client)
        wait_for_client_file(client, _MARKER, expected_text="v2\n", timeout=120.0)
        client.stop(force=False)


@scenario("rc12-client-interop", description="A real rc.12 client installs and updates from the current server", groups=("release",), targets=("26.2-fabric", "1.20.1-forge"))
def rc12_client_interop(case: TestCase) -> None:
    _sync(case, case.artifact, legacy_autotest_jar(_TAG), hashes=True)


@scenario("rc12-server-interop", description="The current client installs and updates from a real rc.12 server", groups=("release",), targets=("26.2-fabric", "1.20.1-forge"))
def rc12_server_interop(case: TestCase) -> None:
    _sync(case, legacy_autotest_jar(_TAG), case.artifact, hashes=False)
