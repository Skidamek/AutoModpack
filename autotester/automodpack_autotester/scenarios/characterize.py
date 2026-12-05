"""Characterization scenarios that pin today's client update-engine behavior before its simplification."""
from __future__ import annotations

import hashlib
import json
import threading
import time
from pathlib import Path

from ..bridge import BridgeClient
from ..harness import TestCase
from . import accept_certificate_and_confirm, scenario, wait_for_client_file, wait_for_tls_fingerprint

_TRANSACTION_REL = "automodpack/client/update-transaction.json"
_ACTIVE_DIR = "automodpack/client/active"
_VOLATILE_PREFIXES = (
    "logs",
    "crash-reports",
    "automodpack/autotest",
    "automodpack/helper",
)


def _snapshot_tree(root: Path) -> dict[str, tuple[int, int, str]]:
    snapshot: dict[str, tuple[int, int, str]] = {}
    for path in sorted(root.rglob("*")):
        if not path.is_file():
            continue
        relative = path.relative_to(root).as_posix()
        if any(relative == prefix or relative.startswith(prefix + "/") for prefix in _VOLATILE_PREFIXES):
            continue
        stat = path.stat()
        with path.open("rb") as stream:
            digest = hashlib.file_digest(stream, "sha256").hexdigest()
        snapshot[relative] = (stat.st_size, stat.st_mtime_ns, digest)
    return snapshot


_EXPECTED_CHURN = (
    "servers.dat",
    "servers.dat_old",
    "options.txt",
    "config/fml.toml",
    "config/forge-client.toml",
    "config/forge-common.toml",
    "automodpack/.clock",
    "automodpack/file-cache.bin",
    "automodpack/mod-cache.bin",
    "automodpack/platform-cache.bin",
)


def _is_join_state(relative: str) -> bool:
    """Vanilla join bookkeeping, loader-owned config the harness reseeds per boot, and AutoModpack's own caches."""
    if relative in _EXPECTED_CHURN:
        return True
    return relative.startswith("automodpack/packs/") and relative.endswith("/connection.json")


def _assert_tree_unchanged(before: dict[str, tuple[int, int, str]], after: dict[str, tuple[int, int, str]]) -> None:
    changed = sorted(path for path in before.keys() & after.keys() if before[path] != after[path] and not _is_join_state(path))
    added = sorted(path for path in after.keys() - before.keys() if not _is_join_state(path))
    removed = sorted(path for path in before.keys() - after.keys() if not _is_join_state(path))
    assert not (changed or added or removed), f"game tree changed: changed={changed[:10]} added={added[:10]} removed={removed[:10]}"


def _replace_game_file(client, relative: str, content: str) -> None:
    """Replace the path so a hardlink to the CAS object is never truncated in place."""
    (client.game_dir / relative).unlink(missing_ok=True)
    client.write_game_file(relative, content.encode("utf-8"))


def _wait_apply_settled(client, *, timeout: float = 120.0, stable_seconds: float = 0.5) -> None:
    transaction = client.game_dir / _TRANSACTION_REL
    absent_since: float | None = None
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        if transaction.exists():
            absent_since = None
        else:
            absent_since = absent_since if absent_since is not None else time.monotonic()
            if time.monotonic() - absent_since >= stable_seconds:
                return
        time.sleep(0.05)
    raise TimeoutError(f"update transaction did not settle within {timeout}s")


def _wait_ready_through_restart(case: TestCase, client) -> tuple[BridgeClient, list[str]]:
    completed_logs: list[str] = []
    for attempt in range(3):
        try:
            return client.wait_ready(timeout=float(case.settings["timeouts"]["clientStartSeconds"])), completed_logs
        except RuntimeError as error:
            if "exited early" not in str(error) or attempt == 2:
                raise
            completed_logs.append(client.game_log())
            client.start(fast_timers=case.fast_timers)
    raise AssertionError("unreachable")


def _wait_in_world_without(bridge: BridgeClient, forbidden: tuple[str, ...], *, timeout: float = 90.0) -> None:
    deadline = time.monotonic() + timeout
    last_screen = None
    while time.monotonic() < deadline:
        state = bridge.state()
        last_screen = state.get("screenName")
        assert last_screen not in forbidden, f"unexpected screen {last_screen!r}"
        if state.get("inWorld"):
            return
        time.sleep(0.05)
    raise TimeoutError(f"client did not reach the world within {timeout}s; last screen={last_screen!r}")


def _wait_for_game_content(client, relative: str, expected: str, *, timeout: float = 120.0) -> None:
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        if client.read_game_file(relative) == expected:
            return
        time.sleep(0.1)
    raise TimeoutError(f"game file {relative!r} did not return to the pack version within {timeout}s")


def _install_via_join(case: TestCase, client, marker_rel: str, marker_value: str) -> BridgeClient:
    case.server.start()
    client.start(fast_timers=case.fast_timers)
    case.server.wait_ready(timeout=float(case.settings["timeouts"]["serverStartSeconds"]))
    bridge = client.wait_ready(timeout=float(case.settings["timeouts"]["clientStartSeconds"]))
    bridge.connect(f"{case.server.host}:{case.server.game_port}")
    accept_certificate_and_confirm(case, bridge, check_layout=False)
    wait_for_client_file(client, marker_rel, expected_text=marker_value, timeout=150.0)
    _wait_apply_settled(client)
    return bridge


@scenario(
    "noop-rejoin",
    description="Rejoin an installed pack with nothing changed: no review, no restart, no rewritten pack file",
    groups=("characterize",),
)
def noop_rejoin(case: TestCase) -> None:
    """Joining today rewrites only the server list entry, the pack connection record, and Minecraft's options, never pack content."""
    marker_rel = "config/amp-noop-marker.txt"
    marker_val = "noop-v1\n"

    with case.step("stage and install generation v1"):
        case.configure_server(connection_mode="HOLEPUNCH")
        case.stage_server_file(marker_rel, marker_val)
        case.stage_server_mod("amp-noop-mod.jar", {"modId": "amp_noop_fx", "version": "1.0.0", "marker": "v1"})
        client = case.client("default")
        _install_via_join(case, client, marker_rel, marker_val)
        client.stop(force=False)

    # Forge rewrites its own config files on the first boot after install, and AutoModpack keeps those edits as
    # overlays, so the first rejoin settles the instance and the second one is the no-op being pinned.
    with case.step("settle with one rejoin"):
        _rejoin(case, client)

    with case.step("snapshot the settled game tree"):
        before = _snapshot_tree(client.game_dir)

    with case.step("relaunch and rejoin with nothing changed"):
        _rejoin(case, client)

    with case.step("assert no game file was rewritten"):
        after = _snapshot_tree(client.game_dir)
        _assert_tree_unchanged(before, after)


def _rejoin(case: TestCase, client) -> None:
    client.start(fast_timers=case.fast_timers)
    bridge = client.wait_ready(timeout=float(case.settings["timeouts"]["clientStartSeconds"]))
    assert bridge.state().get("screenName") == "TitleScreen"
    log_start = len(client.game_log())
    bridge.connect(f"{case.server.host}:{case.server.game_port}")
    _wait_in_world_without(bridge, ("UpdatePreviewScreen", "PackConfirmScreen", "RestartScreen"))
    assert "Restart required because:" not in client.game_log()[log_start:], "a no-op rejoin demanded a restart"
    client.stop(force=False)


@scenario(
    "drift-repair",
    description="A managed file rewritten locally is repaired silently at launch, and active/ drift is put back silently at join",
    groups=("characterize",),
)
def drift_repair(case: TestCase) -> None:
    config_rel = "config/amp-drift.cfg"
    active_rel = f"{_ACTIVE_DIR}/{config_rel}"
    pack_value = "pack-v1\n"

    with case.step("stage a non-editable managed config and install"):
        case.configure_server(
            connection_mode="HOLEPUNCH",
            overrides={"modpack": {"editable": []}, "groups": {"main": {"editable": []}}},
        )
        case.stage_server_file(config_rel, pack_value)
        client = case.client("default")
        _install_via_join(case, client, config_rel, pack_value)
        client.stop(force=False)

    with case.step("overwrite the managed config and relaunch"):
        _replace_game_file(client, config_rel, "drifted-config\n")
        client.start(fast_timers=case.fast_timers)
        bridge = client.wait_ready(timeout=float(case.settings["timeouts"]["clientStartSeconds"]))
        _wait_for_game_content(client, config_rel, pack_value)
        assert bridge.state().get("screenName") == "TitleScreen", "config drift opened a screen at launch"
        launch_log = client.game_log()
        assert "Launch apply reused the active projection" in launch_log or "Launch apply completed" in launch_log, "config drift was not repaired by the launch apply"
        assert "Restart required because:" not in launch_log, "config drift demanded a restart"
        client.stop(force=False)

    with case.step("corrupt active/ and relaunch: launch repairs it silently"):
        _replace_game_file(client, active_rel, "drifted-active-launch\n")
        client.start(fast_timers=case.fast_timers)
        bridge = client.wait_ready(timeout=float(case.settings["timeouts"]["clientStartSeconds"]))
        _wait_for_game_content(client, active_rel, pack_value)
        assert bridge.state().get("screenName") == "TitleScreen", "active/ drift opened a screen at launch"
        assert "Launch apply completed" in client.game_log(), "active/ drift was not repaired at launch"
        assert "Restart required because:" not in client.game_log(), "active/ drift demanded a restart at launch"

    with case.step("corrupt active/ while running and join: it is put back without a review"):
        _replace_game_file(client, active_rel, "drifted-active-join\n")
        bridge.connect(f"{case.server.host}:{case.server.game_port}")
        bridge.wait_in_world(timeout=120.0)
        _wait_for_game_content(client, active_rel, pack_value)
        assert "Active projection requires update!" not in client.game_log(), "join-time active/ drift went through the update review"
        client.stop(force=False)


@scenario(
    "preload-first-install",
    description="A trusted bootstrap installs at launch before mods load; the target mod is present in the world",
    groups=("characterize",),
)
def preload_first_install(case: TestCase) -> None:
    marker_rel = "config/amp-preload-marker.txt"
    marker_val = "preload-v1\n"
    mod_filename = "amp-preload-mod.jar"

    with case.step("stage the pack and write an install bootstrap"):
        case.configure_server(connection_mode="HOLEPUNCH")
        case.stage_server_file(marker_rel, marker_val)
        case.stage_server_mod(mod_filename, {"modId": "amp_preload_fx", "version": "1.0.0", "marker": "v1"})
        case.server.start()
        case.server.wait_ready(timeout=float(case.settings["timeouts"]["serverStartSeconds"]))
        assert case.server.rcon("automodpack generate").returncode == 0
        case.server.wait_for_log(r"\[Rcon: (PUBLISHED|NO_CHANGES|FAILED)", timeout=120.0)
        fingerprint = wait_for_tls_fingerprint(case)
        projection = json.loads((case.server.server_dir / "automodpack" / "server" / "current-projection.json").read_text(encoding="utf-8"))
        secret = (case.server.server_dir / "automodpack" / "credentials" / "provisioning-secret").read_text(encoding="utf-8").strip()
        address = f"{case.server.host}:{case.server.game_port}"
        bootstrap = {
            "origin": address,
            "fingerprint": fingerprint,
            "modpackId": projection["policy"]["modpackId"],
            "endpoint": address,
            "connectionMode": "HOLEPUNCH",
            "secret": secret,
        }
        client = case.client("default")
        client.write_game_file("automodpack/automodpack-bootstrap.json", (json.dumps(bootstrap) + "\n").encode("utf-8"))

    with case.step("launch a fresh client so the bootstrap installs before mods load"):
        client.start(fast_timers=case.fast_timers)
        bridge, completed_logs = _wait_ready_through_restart(case, client)
        first_launch_log = completed_logs[0] if completed_logs else client.game_log()
        assert "Launch apply completed" in first_launch_log, "the bootstrap did not install during the first launch"
        assert "Launch apply is waiting for first-install review" not in first_launch_log, "a trusted bootstrap waited for review"
        assert client.read_game_file(marker_rel) == marker_val
        assert client.read_game_file(f"mods/{mod_filename}") is not None or client.read_game_file(f"{_ACTIVE_DIR}/mods/{mod_filename}") is not None, "the pack mod never landed in the active pack"

    with case.step("join and verify the mod loaded in world"):
        bridge.connect(f"{case.server.host}:{case.server.game_port}")
        _wait_in_world_without(bridge, ("UpdatePreviewScreen", "PackConfirmScreen", "RestartScreen"))
        loaded_log = client.game_log()
        assert "amp_preload_fx" in loaded_log or mod_filename in loaded_log or "AutoModpack autotest fixture" in loaded_log, "the target mod was not discovered by the loader"
        client.stop(force=False)


@scenario(
    "fault-sigkill-mid-apply",
    description="SIGKILL during an update apply, then relaunch and verify a complete old or complete new generation",
    groups=("characterize", "faults"),
)
def fault_sigkill_mid_apply(case: TestCase) -> None:
    marker_rel = "config/amp-sigkill-marker.txt"
    bulk_rel = "config/amp-sigkill-bulk/{:03d}.txt"
    bulk_count = 256

    with case.step("stage and install generation v1"):
        case.configure_server(
            connection_mode="HOLEPUNCH",
            overrides={"modpack": {"editable": []}, "groups": {"main": {"editable": []}}},
        )
        case.stage_server_file(marker_rel, "v1\n")
        for index in range(bulk_count):
            case.stage_server_file(bulk_rel.format(index), f"v1-{index}\n")
        client = case.client("default")
        _install_via_join(case, client, marker_rel, "v1\n")
        client.stop(force=False)

    with case.step("relaunch the installed v1 client"):
        client.start(fast_timers=case.fast_timers)
        bridge = client.wait_ready(timeout=float(case.settings["timeouts"]["clientStartSeconds"]))
        assert bridge.state().get("screenName") == "TitleScreen"

    with case.step("publish a large generation v2 while the client is running"):
        case.stage_server_file(marker_rel, "v2\n")
        for index in range(bulk_count):
            case.stage_server_file(bulk_rel.format(index), f"v2-{index}\n")
        result = case.server.rcon("automodpack generate")
        assert result.returncode == 0, f"RCON generate failed: {result.output}"
        case.server.wait_for_log(r"\[Rcon: (PUBLISHED|NO_CHANGES|FAILED)", timeout=120.0)

    with case.step("start the v2 apply and SIGKILL once the apply journal is live"):
        bridge.connect(f"{case.server.host}:{case.server.game_port}")

        def drive_apply() -> None:
            try:
                accept_certificate_and_confirm(case, bridge, check_layout=False)
            except Exception:
                pass

        driver = threading.Thread(target=drive_apply, daemon=True)
        driver.start()
        transaction = client.game_dir / _TRANSACTION_REL
        deadline = time.monotonic() + 120.0
        while time.monotonic() < deadline:
            if transaction.is_file():
                journal = transaction.read_text(encoding="utf-8", errors="replace")
                if "COMMITTED" in journal:
                    raise AssertionError("the update apply finished before it could be killed")
                if "PREPARING" in journal:
                    break
            time.sleep(0.002)
        else:
            raise TimeoutError("the update apply journal never reached PREPARING")
        client.stop(force=True)

    with case.step("relaunch and verify a complete old or complete new generation"):
        client.start(fast_timers=case.fast_timers)
        bridge, completed_logs = _wait_ready_through_restart(case, client)
        _wait_apply_settled(client)
        boot_log = "\n".join([*completed_logs, client.game_log()])
        assert "Recovering pending update transaction" in boot_log, "the interrupted apply was not recovered at boot"
        assert not (client.game_dir / _TRANSACTION_REL).exists(), "the recovered update transaction was left behind"

        marker = client.read_game_file(marker_rel)
        assert marker in ("v1\n", "v2\n"), f"marker is neither complete generation: {marker!r}"
        version = marker.strip()
        for index in range(bulk_count):
            relative = bulk_rel.format(index)
            game_value = client.read_game_file(relative)
            active_value = client.read_game_file(f"{_ACTIVE_DIR}/{relative}")
            assert game_value == f"{version}-{index}\n", f"{relative} is not from the {version} generation: {game_value!r}"
            assert active_value == game_value, f"active/ copy of {relative} differs from the game copy: {active_value!r}"

    with case.step("join and verify the recovered client boots into the world"):
        bridge.connect(f"{case.server.host}:{case.server.game_port}")
        _wait_in_world_without(bridge, ("UpdatePreviewScreen", "PackConfirmScreen", "RestartScreen"))
        client.stop(force=False)
