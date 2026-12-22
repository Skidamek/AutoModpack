"""Characterization scenarios that pin today's client update-engine behavior before its simplification."""
from __future__ import annotations

import hashlib
import io
import json
import threading
import time
import zipfile
from pathlib import Path

from ..bridge import AUTOTEST_DIR, BridgeClient, Selector, select_elements
from ..harness import TestCase
from ..mod_fixtures import pack_metadata_for, write_valid_mod_fixture
from . import (
    UPDATE_JOURNAL_REL,
    accept_certificate_and_confirm,
    rcon_generate,
    scenario,
    start_through_restart,
    wait_for_client_file,
    wait_for_tls_fingerprint,
    wait_for_update_journal_settled,
)

_ACTIVE_DIR = "automodpack/client/active"
_VOLATILE_PREFIXES = (
    "logs",
    "crash-reports",
    "automodpack/helper",
    AUTOTEST_DIR,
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
    "config/forge-resource-caching.toml",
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
    client.remove_game_file(relative)
    client.write_game_file(relative, content.encode("utf-8"))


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


def _install_via_join(case: TestCase, client, marker_rel: str, marker_value: str) -> BridgeClient:
    case.server.start()
    client.start(fast_timers=case.fast_timers)
    case.server.wait_ready(timeout=float(case.settings["timeouts"]["serverStartSeconds"]))
    bridge = client.wait_ready(timeout=float(case.settings["timeouts"]["clientStartSeconds"]))
    bridge.connect(f"{case.server.host}:{case.server.game_port}")
    accept_certificate_and_confirm(case, bridge, check_layout=False)
    wait_for_client_file(client, marker_rel, expected_text=marker_value, timeout=150.0)
    wait_for_update_journal_settled(client, stable_seconds=0.5)
    return bridge


def _object_rel(content: str) -> str:
    sha1 = hashlib.sha1(content.encode("utf-8")).hexdigest()
    return f"automodpack/objects/{sha1[:2]}/{sha1[2:]}"


def _server_object(case: TestCase, content: str) -> Path:
    sha1 = hashlib.sha1(content.encode("utf-8")).hexdigest()
    return case.server.server_dir / "automodpack/server/data/objects" / sha1[:2] / sha1[2:]


def _to_installed_modpacks(bridge: BridgeClient) -> None:
    bridge.click(Selector(role="button", key="menu.multiplayer", enabled=True), timeout=15.0)
    bridge.wait_screen("JoinMultiplayerScreen", timeout=30.0)
    bridge.click(Selector(role="button", key="automodpack.packManager.button", enabled=True), timeout=15.0)
    bridge.wait_screen("InstalledModpacksScreen", timeout=30.0)


def _open_pack_settings(bridge: BridgeClient, address: str) -> None:
    _to_installed_modpacks(bridge)
    bridge.click(Selector(role="other", text=address), timeout=15.0)
    bridge.wait_screen("ModpackSettingsScreen", timeout=30.0)


def _pack_address(case: TestCase) -> str:
    return f"{case.server.host}:{case.server.game_port}"


def _client_state(client) -> dict:
    raw = client.read_game_file("automodpack/client/state.json")
    assert raw is not None, "client state.json is missing"
    return json.loads(raw)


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
    _wait_in_world_without(bridge, ("UpdatePreviewScreen", "PackConfirmScreen", "Restart"))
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
        wait_for_client_file(client, config_rel, expected_text=pack_value)
        assert bridge.state().get("screenName") == "TitleScreen", "config drift opened a screen at launch"
        launch_log = client.game_log()
        assert "Launch apply reused the active projection" in launch_log or "Launch apply completed" in launch_log, "config drift was not repaired by the launch apply"
        assert "Restart required because:" not in launch_log, "config drift demanded a restart"
        client.stop(force=False)

    with case.step("corrupt active/ and relaunch: launch repairs it silently"):
        _replace_game_file(client, active_rel, "drifted-active-launch\n")
        client.start(fast_timers=case.fast_timers)
        bridge = client.wait_ready(timeout=float(case.settings["timeouts"]["clientStartSeconds"]))
        wait_for_client_file(client, active_rel, expected_text=pack_value)
        assert bridge.state().get("screenName") == "TitleScreen", "active/ drift opened a screen at launch"
        assert "Launch apply completed" in client.game_log(), "active/ drift was not repaired at launch"
        assert "Restart required because:" not in client.game_log(), "active/ drift demanded a restart at launch"

    with case.step("corrupt active/ while running and join: it is put back without a review"):
        _replace_game_file(client, active_rel, "drifted-active-join\n")
        bridge.connect(f"{case.server.host}:{case.server.game_port}")
        bridge.wait_in_world(timeout=120.0)
        wait_for_client_file(client, active_rel, expected_text=pack_value)
        assert "Active projection requires update!" not in client.game_log(), "join-time active/ drift went through the update review"
        client.stop(force=False)


_BOOTSTRAP_ENTRY = "overrides/automodpack/automodpack-bootstrap.json"


def _write_install_bootstrap(case: TestCase, client) -> Path:
    """Give the client the running server's install bootstrap, and return the folder with the launcher packs it came from."""
    address = f"{case.server.host}:{case.server.game_port}"
    assert case.server.rcon(f'automodpack host bootstrap install "{address}" name Starter').returncode == 0
    exports = case.server.server_dir / "automodpack" / "exports"
    # The CurseForge zip is written last, so once it exists both packs are complete.
    deadline = time.monotonic() + 60.0
    while not (exports / "Starter-install.zip").exists():
        assert time.monotonic() < deadline, "the bootstrap command wrote no launcher packs"
        time.sleep(0.25)
    with zipfile.ZipFile(exports / "Starter-install.mrpack") as mrpack:
        client.write_game_file("automodpack/automodpack-bootstrap.json", mrpack.read(_BOOTSTRAP_ENTRY))
    return exports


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
        rcon_generate(case)
        wait_for_tls_fingerprint(case)
        client = case.client("default")
        exports = _write_install_bootstrap(case, client)
        with zipfile.ZipFile(exports / "Starter-install.mrpack") as mrpack, zipfile.ZipFile(exports / "Starter-install.zip") as curseforge:
            assert mrpack.read(_BOOTSTRAP_ENTRY) == curseforge.read(_BOOTSTRAP_ENTRY)
            [server_jar] = (case.server.server_dir / "mods").glob("automodpack-*.jar")
            [packed_jar] = [name for name in curseforge.namelist() if name.startswith("overrides/mods/")]
            assert curseforge.read(packed_jar) == server_jar.read_bytes(), "the pack must ship the server's own AutoModpack"

    with case.step("launch a fresh client so the bootstrap installs before mods load"):
        bridge, completed_logs = start_through_restart(case, client)
        first_launch_log = completed_logs[0] if completed_logs else client.game_log()
        assert "Launch apply completed" in first_launch_log, "the bootstrap did not install during the first launch"
        assert "Launch apply is waiting for first-install review" not in first_launch_log, "a trusted bootstrap waited for review"
        assert client.read_game_file(marker_rel) == marker_val
        assert client.read_game_file(f"mods/{mod_filename}") is not None or client.read_game_file(f"{_ACTIVE_DIR}/mods/{mod_filename}") is not None, "the pack mod never landed in the active pack"

    with case.step("join and verify the mod loaded in world"):
        bridge.connect(f"{case.server.host}:{case.server.game_port}")
        _wait_in_world_without(bridge, ("UpdatePreviewScreen", "PackConfirmScreen", "Restart"))
        loaded_log = client.game_log()
        assert "amp_preload_fx" in loaded_log or mod_filename in loaded_log or "AutoModpack autotest fixture" in loaded_log, "the target mod was not discovered by the loader"
        updated = "Modpack updated"
        assert all(toast["title"] != updated for toast in bridge.gui()["toasts"]), "a first install was announced as an update"
        client.stop(force=False)

    with case.step("take an update at launch and announce it once"):
        case.stage_server_file(marker_rel, "preload-v2\n")
        rcon_generate(case)
        bridge, _ = start_through_restart(case, client)
        assert client.read_game_file(marker_rel) == "preload-v2\n"
        bridge.wait_until(lambda g: any(toast["title"] == updated for toast in g["toasts"]), timeout=10.0, desc="launch update toast")
        client.stop(force=False)


@scenario(
    "preload-loader-config",
    description="A NeoForge dependency override merged into fml.toml at launch already counts for the mod installed in that launch",
    groups=("characterize",),
    loaders=("neoforge",),
)
def preload_loader_config(case: TestCase) -> None:
    fml_rel = "config/fml.toml"
    mod_id = "amp_override_fx"
    pack_dir = "automodpack/host-modpack/main"

    with case.step("publish a client mod that only loads with the dependency override shipped beside it"):
        case.configure_server(connection_mode="HOLEPUNCH", overrides={"modpack": {"merge": [fml_rel]}})
        fixture = {"modId": mod_id, "version": "1.0.0", "marker": "v1", "neoforgeIncompatible": ["minecraft"]}
        write_valid_mod_fixture(case.server.server_dir / pack_dir / "mods" / "amp-override-mod.jar", fixture, case.target.minecraft)
        case.stage_server_file(f"{pack_dir}/{fml_rel}", f'[dependencyOverrides]\n{mod_id} = ["-minecraft"]\n')
        case.server.start()
        case.server.wait_ready(timeout=float(case.settings["timeouts"]["serverStartSeconds"]))
        rcon_generate(case)
        wait_for_tls_fingerprint(case)
        client = case.client("default")
        _write_install_bootstrap(case, client)

    with case.step("install at launch and reach the title screen in the same launch"):
        client.start(fast_timers=case.fast_timers)
        bridge = client.wait_ready(timeout=float(case.settings["timeouts"]["clientStartSeconds"]))
        bridge.wait_screen("TitleScreen", timeout=30.0)
        assert "Launch apply completed" in client.game_log(), "the pack was not installed during this launch"
        assert mod_id in client.read_game_file(fml_rel), "the dependency override was not merged"
        assert "earlyWindowControl = false" in client.read_game_file(fml_rel), "the merge lost the player's own setting"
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
        rcon_generate(case)

    with case.step("start the v2 apply and SIGKILL once the apply journal is live"):
        kill_mid_apply = client.arm_kill(UPDATE_JOURNAL_REL, "PREPARING", too_late="COMMITTED")
        bridge.connect(f"{case.server.host}:{case.server.game_port}")

        def drive_apply() -> None:
            try:
                accept_certificate_and_confirm(case, bridge, check_layout=False)
            except Exception:
                pass

        driver = threading.Thread(target=drive_apply, daemon=True)
        driver.start()
        kill_mid_apply()

    with case.step("relaunch and verify a complete old or complete new generation"):
        bridge, completed_logs = start_through_restart(case, client)
        wait_for_update_journal_settled(client, stable_seconds=0.5)
        boot_log = "\n".join([*completed_logs, client.game_log()])
        assert "Recovering pending update transaction" in boot_log, "the interrupted apply was not recovered at boot"
        assert not client.game_file_exists(UPDATE_JOURNAL_REL), "the recovered update transaction was left behind"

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
        _wait_in_world_without(bridge, ("UpdatePreviewScreen", "PackConfirmScreen", "Restart"))
        client.stop(force=False)


def _client_generations(client, generations: int) -> list[int]:
    """The generations whose marker file the client still holds in its shared store."""
    return [generation for generation in range(1, generations + 1) if client.game_file_exists(_object_rel(f"gen-{generation}\n"))]


@scenario(
    "retention-prune-rollback",
    description="With no days to keep, a server deletes the oldest of six generations right after the publish, and a client once its timeline forgets older snapshots, while a retained rollback applies and Clean up keeps only the active and the newest version",
    groups=("characterize",),
)
def retention_prune_rollback(case: TestCase) -> None:
    marker_rel = "config/amp-retention-marker.txt"
    active_marker_rel = f"{_ACTIVE_DIR}/{marker_rel}"
    generations = 6
    client = case.client("default")

    with case.step("stage the server and install generation 1"):
        case.configure_server(
            connection_mode="HOLEPUNCH",
            # Only the marker: Forge rewrites its own configs at every launch, and each rewrite is a timeline row.
            overrides={
                "auto-prune-days": 0,
                "modpack": {"editable": []},
                "groups": {"main": {"editable": [], "from-server": [marker_rel]}},
            },
        )
        client.write_game_file("automodpack/client.toml", b"auto-prune-days = 0\n")
        case.stage_server_file(marker_rel, "gen-1\n")
        case.stage_server_file("automodpack/host-modpack/patch-notes.md", "gen-1\n")
        case.server.start()
        case.server.wait_ready(timeout=float(case.settings["timeouts"]["serverStartSeconds"]))
        client.start(fast_timers=case.fast_timers)
        bridge = client.wait_ready(timeout=float(case.settings["timeouts"]["clientStartSeconds"]))
        bridge.connect(_pack_address(case))
        accept_certificate_and_confirm(case, bridge, check_layout=False)
        wait_for_client_file(client, marker_rel, expected_text="gen-1\n", timeout=150.0)
        wait_for_client_file(client, active_marker_rel, expected_text="gen-1\n", timeout=30.0)
        wait_for_update_journal_settled(client, stable_seconds=0.5)
        client.stop(force=False)

    for generation in range(2, generations + 1):
        with case.step(f"publish generation {generation} and launch-apply it"):
            case.stage_server_file(marker_rel, f"gen-{generation}\n")
            rcon_generate(case, notes=f"gen-{generation}")
            client.start(fast_timers=case.fast_timers)
            bridge = client.wait_ready(timeout=float(case.settings["timeouts"]["clientStartSeconds"]))
            wait_for_client_file(client, marker_rel, expected_text=f"gen-{generation}\n", timeout=150.0)
            wait_for_client_file(client, active_marker_rel, expected_text=f"gen-{generation}\n", timeout=30.0)
            wait_for_update_journal_settled(client, stable_seconds=0.5)
            if generation < generations:
                client.stop(force=False)

    with case.step("the server keeps the files of the newest five generations"):
        kept = [generation for generation in range(1, generations + 1) if _server_object(case, f"gen-{generation}\n").is_file()]
        assert kept == list(range(2, generations + 1)), f"the server kept the files of generations {kept}"

    with case.step("forget the snapshots before generation 4, which frees the generations only they needed"):
        assert bridge.state().get("screenName") == "TitleScreen"
        for generation in range(1, generations + 1):
            assert client.game_file_exists(_object_rel(f"gen-{generation}\n")), f"generation {generation} object was not kept before pruning"
        _to_installed_modpacks(bridge)
        bridge.click(Selector(role="button", key="automodpack.management.timelineAndStorage", enabled=True), timeout=15.0)
        bridge.wait_screen("StateHistoryScreen", timeout=30.0)
        bridge.wait_until(
            lambda g: len(select_elements(g, Selector(role="other", text="updated"))) >= generations - 1,
            timeout=30.0,
            desc="the timeline lists every applied generation",
        )
        bridge.click(Selector(role="other", text="updated", index=2), timeout=15.0)
        bridge.click(Selector(role="button", text="Forget older", enabled=True), timeout=15.0)
        bridge.click(Selector(role="button", text="Click again to forget older snapshots", enabled=True), timeout=15.0)
        deadline = time.monotonic() + 60.0
        while _client_generations(client, generations) != [4, 5, 6]:
            assert time.monotonic() < deadline, f"the client kept the files of generations {_client_generations(client, generations)}"
            time.sleep(0.1)

    with case.step("assert generation 1 is no longer offered and roll back to retained generation 4"):
        bridge.click(Selector(role="button", key="automodpack.back", enabled=True), timeout=15.0)
        bridge.wait_screen("InstalledModpacksScreen", timeout=30.0)
        bridge.click(Selector(role="other", text=_pack_address(case)), timeout=15.0)
        bridge.wait_screen("ModpackSettingsScreen", timeout=30.0)
        bridge.click(Selector(role="button", key="automodpack.management.history", enabled=True), timeout=15.0)
        bridge.wait_screen("ContentHistoryScreen", timeout=30.0)
        bridge.wait_until(
            lambda g: any("gen-1" in str(e.get("text") or "") for e in g.get("other") or ())
            and any("gen-4" in str(e.get("text") or "") for e in g.get("other") or ()),
            timeout=20.0,
            desc="both the pruned and retained generations are listed",
        )
        rows = [str(e.get("text") or "") for e in bridge.gui().get("other") or ()]
        pruned_row = next(text for text in rows if "gen-1" in text)
        retained_row = next(text for text in rows if "gen-4" in text)
        assert "Not kept on this computer" in pruned_row, f"the pruned generation must be marked not restorable: {pruned_row}"
        assert "You had this" not in pruned_row, f"the pruned generation must not be offered a rollback: {pruned_row}"
        assert "You had this" in retained_row, f"generation 4 must be offered a rollback: {retained_row}"
        bridge.click(Selector(role="other", text="gen-1"), timeout=15.0)
        bridge.wait_screen("ChangeBrowserScreen", timeout=30.0)
        assert not select_elements(
            bridge.gui(), Selector(role="button", key="automodpack.history.restore")
        ), "the pruned generation still offered a restore button"
        bridge.click(Selector(role="button", key="automodpack.back", enabled=True), timeout=15.0)
        bridge.wait_screen("ContentHistoryScreen", timeout=30.0)
        bridge.click(Selector(role="other", text="gen-4"), timeout=15.0)
        bridge.wait_screen("ChangeBrowserScreen", timeout=30.0)
        restore = Selector(role="button", key="automodpack.history.restore", enabled=True)
        bridge.click(restore, timeout=15.0)
        bridge.wait_screen("UpdatePreviewScreen", timeout=60.0)
        bridge.click(Selector(role="button", key="automodpack.update.rollbackApply", enabled=True), timeout=15.0)
        wait_for_client_file(client, marker_rel, expected_text="gen-4\n", timeout=120.0)
        wait_for_client_file(client, active_marker_rel, expected_text="gen-4\n", timeout=30.0)
        wait_for_update_journal_settled(client, stable_seconds=0.5)
        assert _client_generations(client, generations) == [4, 5, 6], "the rollback brought back a pruned generation"
        client.stop(force=False)

    with case.step("clean up keeps the active and the newest generation, and pack history still offers the newest"):
        client.start(fast_timers=case.fast_timers)
        bridge = client.wait_ready(timeout=float(case.settings["timeouts"]["clientStartSeconds"]))
        _to_installed_modpacks(bridge)
        bridge.click(Selector(role="button", key="automodpack.management.timelineAndStorage", enabled=True), timeout=15.0)
        bridge.wait_screen("StateHistoryScreen", timeout=30.0)
        bridge.click(Selector(role="button", key="automodpack.storage.cleanupShort", enabled=True), timeout=30.0)
        bridge.click(Selector(role="button", text="Free ", enabled=True), timeout=15.0)
        bridge.wait_until(lambda g: _client_generations(client, generations) == [4, 6], timeout=60.0, desc="only the active and the newest generation keep their files")
        bridge.click(Selector(role="button", key="automodpack.back", enabled=True), timeout=15.0)
        bridge.wait_screen("InstalledModpacksScreen", timeout=30.0)
        bridge.click(Selector(role="other", text=_pack_address(case)), timeout=15.0)
        bridge.wait_screen("ModpackSettingsScreen", timeout=30.0)
        bridge.click(Selector(role="button", key="automodpack.management.history", enabled=True), timeout=15.0)
        bridge.wait_screen("ContentHistoryScreen", timeout=30.0)
        rows = bridge.wait_until(
            lambda g: [text for e in g.get("other") or () if "gen-" in (text := str(e.get("text") or ""))] or None,
            timeout=20.0,
            desc="pack history lists its generations",
        )
        offered = [generation for generation in range(1, generations + 1) if any(f"gen-{generation}" in row and "You had this" in row for row in rows)]
        assert offered == [6], f"pack history offers generations {offered}: {rows}"
        client.stop(force=False)


@scenario(
    "detach-edit-isolation",
    description="A detached active projection file is a private copy: editing it leaves the shared object intact and resuming syncing puts the original bytes back",
    groups=("characterize",),
)
def detach_edit_isolation(case: TestCase) -> None:
    marker_rel = "config/amp-detach-marker.txt"
    active_rel = f"{_ACTIVE_DIR}/{marker_rel}"
    original = "detach-original\n"
    edited = "detach-edited-locally\n"
    object_rel = _object_rel(original)
    original_sha1 = hashlib.sha1(original.encode("utf-8")).hexdigest()
    client = case.client("default")

    with case.step("stage the pack and install it with a hard-linked active projection"):
        case.configure_server(
            connection_mode="HOLEPUNCH",
            overrides={"modpack": {"editable": []}, "groups": {"main": {"editable": []}}},
        )
        case.stage_server_file(marker_rel, original)
        _install_via_join(case, client, marker_rel, original)
        assert client.read_game_file(active_rel) == original
        assert client.read_game_file(object_rel) == original
        assert _client_state(client)["active"]["detached"] is False
        client.stop(force=False)

    with case.step("relaunch and detach through the pack settings Stop syncing button"):
        client.start(fast_timers=case.fast_timers)
        bridge = client.wait_ready(timeout=float(case.settings["timeouts"]["clientStartSeconds"]))
        assert bridge.state().get("screenName") == "TitleScreen"
        _open_pack_settings(bridge, _pack_address(case))
        bridge.click(Selector(role="button", key="automodpack.management.stopSyncing", enabled=True), timeout=15.0)
        bridge.wait_until(
            lambda g: select_elements(g, Selector(role="button", key="automodpack.management.resumeSyncing", enabled=True)),
            timeout=30.0,
            desc="the settings screen offers Resume syncing after detach",
        )
        assert _client_state(client)["active"]["detached"] is True
        assert client.read_game_file(active_rel) == original

    with case.step("edit the detached projection file and prove the object store copy is unchanged"):
        client.write_game_file(active_rel, edited.encode("utf-8"))
        assert client.read_game_file(active_rel) == edited, "the detached projection file did not keep the edit"
        store_copy = client.read_game_file(object_rel)
        assert store_copy == original, "editing the detached file changed the shared object store copy"
        assert hashlib.sha1(store_copy.encode("utf-8")).hexdigest() == original_sha1

    with case.step("resume syncing so the object store original bytes are re-applied"):
        bridge.click(Selector(role="button", key="automodpack.management.resumeSyncing", enabled=True), timeout=15.0)
        deadline = time.monotonic() + 120.0
        while time.monotonic() < deadline:
            state = bridge.state()
            screen = state.get("screenName")
            if screen in ("UpdatePreviewScreen", "PackConfirmScreen"):
                g = bridge.gui()
                for key in ("automodpack.update.apply", "automodpack.confirm", "automodpack.firstConnect.download"):
                    if select_elements(g, Selector(role="button", key=key, enabled=True)):
                        bridge.click(Selector(role="button", key=key, enabled=True), timeout=15.0)
                        break
                time.sleep(0.1)
                continue
            active_state = _client_state(client)["active"]
            if active_state["detached"] is False and client.read_game_file(active_rel) == original:
                break
            time.sleep(0.05)
        else:
            raise TimeoutError(
                f"resuming syncing did not re-attach and restore the original bytes; screen={bridge.state().get('screenName')!r}"
            )
        assert client.read_game_file(active_rel) == original, "re-attaching did not restore the object's original bytes"
        assert client.read_game_file(marker_rel) == original
        store_copy = client.read_game_file(object_rel)
        assert store_copy == original
        assert hashlib.sha1(store_copy.encode("utf-8")).hexdigest() == original_sha1
        client.stop(force=False)


def _with_options_version(text: str, target) -> str:
    if any(line.startswith("version:") for line in text.splitlines()):
        return text
    data_version = {
        "1.18.2": "2975",
        "1.19.2": "3120",
        "1.20.1": "3465",
        "1.21.1": "3955",
        "1.21.4": "4189",
        "1.21.5": "4325",
        "1.21.8": "4440",
        "1.21.10": "4556",
        "1.21.11": "4671",
        "26.1.2": "4790",
        "26.2": "4903",
        "26.3": "5023",
        "26.4.1": "5141",
    }.get(target.minecraft)
    assert data_version is not None, f"no options data version for {target.minecraft}"
    return f"version:{data_version}\n{text}"


def _set_options_line(text: str, prefix: str, value: str) -> str:
    lines = text.splitlines()
    replaced = False
    for index, line in enumerate(lines):
        if line.startswith(prefix):
            lines[index] = f"{prefix}{value}"
            replaced = True
            break
    if not replaced:
        lines.append(f"{prefix}{value}")
    return "\n".join(lines) + "\n"


def _options_value(text: str, prefix: str) -> str:
    for line in text.splitlines():
        if line.startswith(prefix):
            return line[len(prefix):]
    raise AssertionError(f"options.txt is missing the {prefix!r} line")


def _wait_client_options(client, gui_scale: int, jump_key: str, *, timeout: float = 150.0) -> None:
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        text = client.read_game_file("options.txt")
        if text:
            try:
                if _options_value(text, "guiScale:") == str(gui_scale) \
                        and _options_value(text, "key_key.jump:") == jump_key:
                    return
            except AssertionError:
                pass
        time.sleep(0.1)
    raise TimeoutError(f"options.txt did not reach guiScale={gui_scale} and jumpKey={jump_key} in {timeout}s")


_OPTIONS_TARGETS = (
    "1.18.2-fabric",
    "1.18.2-forge",
    "1.19.2-fabric",
    "1.19.2-forge",
    "1.20.1-fabric",
    "1.20.1-forge",
    "1.21.1-fabric",
    "1.21.1-neoforge",
    "1.21.4-fabric",
    "1.21.4-neoforge",
    "1.21.5-fabric",
    "1.21.5-neoforge",
    "1.21.8-fabric",
    "1.21.8-neoforge",
    "1.21.10-fabric",
    "1.21.10-neoforge",
    "1.21.11-fabric",
    "1.21.11-neoforge",
    "26.1-fabric",
    "26.1-neoforge",
    "26.2-fabric",
    "26.2-neoforge",
    "26.3-fabric",
    "26.3-neoforge",
    "26.4-fabric",
    "26.4-neoforge",
)


def _wait_reload_done(bridge: BridgeClient, reloads_before: int, *, timeout: float = 120.0) -> None:
    bridge.wait_until(
        lambda s: s if s.get("reloadCount", 0) > reloads_before and not s.get("loading") else None,
        timeout=timeout,
        use_gui=False,
        desc="resource reload complete",
    )


def _wait_runtime_options(
    bridge: BridgeClient,
    gui_scale: int,
    jump_key: str,
    *,
    mipmap: int | None = None,
    language: str | None = None,
    timeout: float = 120.0,
) -> None:
    def matches(state: dict) -> dict | None:
        if state.get("guiScale") != gui_scale or state.get("jumpKey") != jump_key:
            return None
        if mipmap is not None and state.get("mipmapLevels") != mipmap:
            return None
        if language is not None and state.get("languageSelected") != language:
            return None
        return state

    wanted = f"guiScale={gui_scale} jumpKey={jump_key}"
    if mipmap is not None:
        wanted += f" mipmapLevels={mipmap}"
    if language is not None:
        wanted += f" language={language}"
    bridge.wait_until(matches, timeout=timeout, use_gui=False, desc=f"runtime options {wanted}")


@scenario(
    "options-reload",
    description="Editable options.txt from the server reloads GUI scale, language, mipmap and a keybind in the running client, then a client edit survives the next join",
    groups=("characterize",),
    targets=_OPTIONS_TARGETS,
)
def options_reload(case: TestCase) -> None:
    address = f"{case.server.host}:{case.server.game_port}"
    client = case.client("default")
    # 26.4 needs a rendered client, and the harness seeds guiScale 2 for rendered clients.
    baseline_gui = 2 if case.target.needs_render else 1
    server_gui = 1 if baseline_gui == 2 else 2

    with case.step("create a complete client options.txt baseline"):
        client.start(fast_timers=case.fast_timers)
        client.wait_ready(timeout=float(case.settings["timeouts"]["clientStartSeconds"]))
        client.stop(force=False)
        original = client.read_game_file("options.txt")
        assert original, "a clean client boot did not write options.txt"
        original = _with_options_version(original, case.target)
        client_options = _set_options_line(original, "guiScale:", str(baseline_gui))
        client_options = _set_options_line(client_options, "key_key.jump:", "key.keyboard.j")
        server_options = _set_options_line(original, "guiScale:", str(server_gui))
        server_options = _set_options_line(server_options, "key_key.jump:", "key.keyboard.k")
        server_options = _set_options_line(server_options, "mipmapLevels:", "0")
        server_options = _set_options_line(server_options, "lang:", "pl_pl")
        client.remove_game_file("options.txt")
        client.write_game_file("options.txt", client_options.encode("utf-8"))

    with case.step("install the pack with editable options.txt and check the server settings apply live"):
        case.configure_server(
            connection_mode="HOLEPUNCH",
            overrides={
                "modpack": {"editable": ["options.txt"]},
                "groups": {
                    "main": {
                        "selection": "REQUIRED",
                        "from-server": ["options.txt"],
                        "editable": ["options.txt"],
                    }
                },
            },
        )
        case.stage_server_file("options.txt", server_options)
        case.server.start()
        client.start(fast_timers=case.fast_timers)
        case.server.wait_ready(timeout=float(case.settings["timeouts"]["serverStartSeconds"]))
        bridge = client.wait_ready(timeout=float(case.settings["timeouts"]["clientStartSeconds"]))
        _wait_runtime_options(bridge, baseline_gui, "key.keyboard.j", timeout=30.0)
        window_width = bridge.state().get("windowWidth")
        reloads_before = bridge.state().get("reloadCount", 0)
        log_before = len(client.game_log())
        bridge.connect(address)
        accept_certificate_and_confirm(case, bridge, check_layout=False)
        _wait_client_options(client, server_gui, "key.keyboard.k")
        _wait_runtime_options(bridge, server_gui, "key.keyboard.k", mipmap=0, language="pl_pl")
        _wait_reload_done(bridge, reloads_before)
        bridge.wait_in_world(timeout=120.0)
        expected_gui_width = (window_width + server_gui - 1) // server_gui
        actual_gui_width = bridge.state().get("guiScaledWidth")
        assert actual_gui_width == expected_gui_width, (
            f"GUI scale did not resize the window: expected width {expected_gui_width} from window width {window_width} at scale {server_gui}, got {actual_gui_width}"
        )
        assert "Reloading ResourceManager:" in client.game_log()[log_before:]
        assert _options_value(client.read_game_file("options.txt"), "guiScale:") == str(server_gui)
        assert _options_value(client.read_game_file("options.txt"), "key_key.jump:") == "key.keyboard.k"
        assert _options_value(client.read_game_file("options.txt"), "mipmapLevels:") == "0"
        assert _options_value(client.read_game_file("options.txt"), "lang:") == "pl_pl"
        client.stop(force=False)

    with case.step("edit options.txt as the client and reconnect without a reset"):
        current = client.read_game_file("options.txt")
        assert current, "options.txt disappeared after the first join"
        edited = _set_options_line(current, "guiScale:", str(baseline_gui))
        edited = _set_options_line(edited, "key_key.jump:", "key.keyboard.l")
        client.remove_game_file("options.txt")
        client.write_game_file("options.txt", edited.encode("utf-8"))
        client.start(fast_timers=case.fast_timers)
        bridge = client.wait_ready(timeout=float(case.settings["timeouts"]["clientStartSeconds"]))
        _wait_runtime_options(bridge, baseline_gui, "key.keyboard.l", mipmap=0, language="pl_pl", timeout=30.0)
        assert bridge.state().get("screenName") == "TitleScreen"
        bridge.connect(address)
        bridge.wait_in_world(timeout=120.0)
        _wait_runtime_options(bridge, baseline_gui, "key.keyboard.l", mipmap=0, language="pl_pl", timeout=30.0)
        stored = client.read_game_file("options.txt")
        assert _options_value(stored, "guiScale:") == str(baseline_gui), "editable options.txt gui scale was reset on rejoin"
        assert _options_value(stored, "key_key.jump:") == "key.keyboard.l", "editable options.txt keybind was reset on rejoin"
        assert _options_value(stored, "mipmapLevels:") == "0"
        assert _options_value(stored, "lang:") == "pl_pl"
        client.stop(force=False)


def _resource_pack_bytes(case: TestCase, title_button: str) -> bytes:
    meta = pack_metadata_for(case.target.minecraft)
    meta["pack"]["description"] = "AutoModpack options reload test"
    buffer = io.BytesIO()
    with zipfile.ZipFile(buffer, "w", compression=zipfile.ZIP_DEFLATED) as archive:
        archive.writestr("pack.mcmeta", json.dumps(meta))
        archive.writestr("assets/minecraft/lang/en_us.json", json.dumps({"menu.singleplayer": title_button}))
    return buffer.getvalue()


@scenario(
    "options-reload-pack",
    description="Editable options.txt selecting a resource pack while in world reloads resources in place and shows the pack",
    groups=("characterize",),
    targets=_OPTIONS_TARGETS,
)
def options_reload_pack(case: TestCase) -> None:
    address = f"{case.server.host}:{case.server.game_port}"
    client = case.client("default")
    pack_rel = "resourcepacks/options-reload-pack.zip"
    pack_id = "file/options-reload-pack.zip"
    title_button = "Options Reload Pack"

    with case.step("create a complete client options.txt baseline"):
        client.start(fast_timers=case.fast_timers)
        client.wait_ready(timeout=float(case.settings["timeouts"]["clientStartSeconds"]))
        client.stop(force=False)
        original = _with_options_version(client.read_game_file("options.txt"), case.target)
        server_options = _set_options_line(original, "guiScale:", "1")
        server_options = _set_options_line(server_options, "key_key.jump:", "key.keyboard.j")

    with case.step("install the pack with an inactive resource pack and check the server settings apply live"):
        case.configure_server(
            connection_mode="HOLEPUNCH",
            overrides={
                "modpack": {"editable": ["options.txt"]},
                "groups": {
                    "main": {
                        "selection": "REQUIRED",
                        "from-server": ["options.txt", pack_rel],
                        "editable": ["options.txt"],
                    }
                },
            },
        )
        case.stage_server_file(pack_rel, _resource_pack_bytes(case, title_button))
        case.stage_server_file("options.txt", server_options)
        case.server.start()
        client.start(fast_timers=case.fast_timers)
        case.server.wait_ready(timeout=float(case.settings["timeouts"]["serverStartSeconds"]))
        bridge = client.wait_ready(timeout=float(case.settings["timeouts"]["clientStartSeconds"]))
        bridge.connect(address)
        accept_certificate_and_confirm(case, bridge, check_layout=False)
        bridge.wait_until(
            lambda s: s.get("inWorld") or s.get("screenName") == "Restart",
            timeout=60.0,
            use_gui=False,
            desc="reach the world or restart prompt after first install",
        )
        if bridge.state().get("screenName") == "Restart":
            bridge.click(Selector(role="button", key="automodpack.restart.cancel", enabled=True), timeout=15.0)
            bridge.wait_until(lambda s: s.get("screenName") != "Restart", timeout=30.0, use_gui=False, desc="leave restart prompt")
            bridge.connect(address)
        bridge.wait_in_world(timeout=120.0)
        _wait_runtime_options(bridge, 1, "key.keyboard.j", timeout=30.0)
        assert _options_value(client.read_game_file("options.txt"), "guiScale:") == "1"

    with case.step("select the installed resource pack while in world and check resources reload in place"):
        updated = _set_options_line(server_options, "resourcePacks:", json.dumps([pack_id], separators=(",", ":")))
        updated = _set_options_line(updated, "guiScale:", "2")
        updated = _set_options_line(updated, "key_key.jump:", "key.keyboard.k")
        case.stage_server_file("options.txt", updated)
        reloads_before = bridge.state().get("reloadCount", 0)
        log_before = len(client.game_log())
        rcon_generate(case)
        _wait_runtime_options(bridge, 2, "key.keyboard.k", timeout=60.0)
        _wait_reload_done(bridge, reloads_before)
        assert bridge.state().get("inWorld"), "in-world options reload left the world"
        reload_lines = [line for line in client.game_log()[log_before:].splitlines() if "Reloading ResourceManager:" in line]
        assert reload_lines, "in-world options reload did not reload Minecraft resources"
        assert "options-reload-pack.zip" in reload_lines[-1], f"the selected resource pack was not loaded: {reload_lines[-1]}"

    with case.step("update the active resource pack without touching options.txt and check resources reload in place"):
        updated_title_button = "Active Pack Reloaded"
        case.stage_server_file(pack_rel, _resource_pack_bytes(case, updated_title_button))
        reloads_before = bridge.state().get("reloadCount", 0)
        log_before = len(client.game_log())
        rcon_generate(case)
        _wait_reload_done(bridge, reloads_before)
        assert bridge.state().get("inWorld"), "in-world active resource pack reload left the world"
        reload_lines = [line for line in client.game_log()[log_before:].splitlines() if "Reloading ResourceManager:" in line]
        assert reload_lines, "updating an active resource pack without options.txt did not reload Minecraft resources"
        assert "options-reload-pack.zip" in reload_lines[-1], f"the updated resource pack was not loaded: {reload_lines[-1]}"
        bridge.disconnect()
        bridge.wait_screen("TitleScreen", timeout=30.0)
        bridge.wait_until(
            lambda g: any(b.get("text") == updated_title_button for b in (g.get("buttons") or [])),
            timeout=120.0,
            desc=f"title button text from the updated active resource pack {updated_title_button!r}",
        )
        client.stop(force=False)


_MODCONFIG_TARGETS = tuple(t for t in _OPTIONS_TARGETS if not t.endswith("-fabric"))


@scenario(
    "modconfig-reload",
    description="Updating a Forge or NeoForge CLIENT ModConfig TOML while in world reloads it synchronously via ConfigTracker with no restart",
    groups=("characterize",),
    targets=_MODCONFIG_TARGETS,
)
def modconfig_reload(case: TestCase) -> None:
    address = f"{case.server.host}:{case.server.game_port}"
    client = case.client("default")
    loader = case.target.loader
    config_rel = f"config/{loader}-client.toml"

    with case.step(f"create baseline {config_rel}"):
        client.start(fast_timers=case.fast_timers)
        client.wait_ready(timeout=float(case.settings["timeouts"]["clientStartSeconds"]))
        client.stop(force=False)
        baseline = client.read_game_file(config_rel)
        assert baseline, f"expected loader to create {config_rel}"
        assert "showLoadWarnings = true" in baseline, f"expected showLoadWarnings = true in {config_rel}"

    with case.step(f"install pack with baseline {config_rel} and enter world"):
        case.configure_server(
            connection_mode="HOLEPUNCH",
            overrides={
                "modpack": {"editable": [config_rel]},
                "groups": {
                    "main": {
                        "selection": "REQUIRED",
                        "from-server": [config_rel],
                        "editable": [config_rel],
                    }
                },
            },
        )
        case.stage_server_file(config_rel, baseline)
        case.server.start()
        client.start(fast_timers=case.fast_timers)
        case.server.wait_ready(timeout=float(case.settings["timeouts"]["serverStartSeconds"]))
        bridge = client.wait_ready(timeout=float(case.settings["timeouts"]["clientStartSeconds"]))
        bridge.connect(address)
        accept_certificate_and_confirm(case, bridge, check_layout=False)
        bridge.wait_until(
            lambda s: s.get("inWorld") or s.get("screenName") == "Restart",
            timeout=60.0,
            use_gui=False,
            desc="reach the world or restart prompt after first install",
        )
        if bridge.state().get("screenName") == "Restart":
            bridge.click(Selector(role="button", key="automodpack.restart.cancel", enabled=True), timeout=15.0)
            bridge.wait_until(lambda s: s.get("screenName") != "Restart", timeout=30.0, use_gui=False, desc="leave restart prompt")
            bridge.connect(address)
        bridge.wait_in_world(timeout=120.0)

    with case.step(f"update {config_rel} in world and verify synchronous ConfigTracker reload"):
        updated = baseline.replace("showLoadWarnings = true", "showLoadWarnings = false", 1)
        case.stage_server_file(config_rel, updated)
        log_before = len(client.game_log())
        rcon_generate(case)
        expected_log = f"Reloaded {'NeoForge' if loader == 'neoforge' else 'Forge'} ModConfig {loader}-client.toml"
        bridge.wait_until(
            lambda _s: expected_log in client.game_log()[log_before:],
            timeout=60.0,
            use_gui=False,
            desc=f"game log to contain {expected_log!r}",
        )
        assert bridge.state().get("inWorld"), "in-world ModConfig reload left the world"
        assert "showLoadWarnings = false" in client.read_game_file(config_rel), f"updated {config_rel} was not kept"
        client.stop(force=False)


@scenario(
    "config-merge-pack",
    description="Merged partial options.txt enables a server resource pack in place while keeping the player's own settings and packs",
    groups=("characterize",),
    targets=_OPTIONS_TARGETS,
)
def config_merge_pack(case: TestCase) -> None:
    address = f"{case.server.host}:{case.server.game_port}"
    client = case.client("default")
    player_pack_rel = "resourcepacks/player-own-pack.zip"
    player_pack_id = "file/player-own-pack.zip"
    server_pack_rel = "resourcepacks/server-merged-pack.zip"
    server_pack_id = "file/server-merged-pack.zip"
    title_button = "Merged Pack Title"

    with case.step("seed a client options.txt with player settings and a player-owned resource pack"):
        client.start(fast_timers=case.fast_timers)
        client.wait_ready(timeout=float(case.settings["timeouts"]["clientStartSeconds"]))
        client.stop(force=False)
        client.write_game_file(player_pack_rel, _resource_pack_bytes(case, "Player Own Pack"))
        original = _with_options_version(client.read_game_file("options.txt"), case.target)
        player_options = _set_options_line(original, "guiScale:", "1")
        player_options = _set_options_line(player_options, "key_key.jump:", "key.keyboard.u")
        player_options = _set_options_line(
            player_options,
            "resourcePacks:",
            json.dumps(["vanilla", player_pack_id], separators=(",", ":")),
        )
        client.write_game_file("options.txt", player_options.encode("utf-8"))

    with case.step("join a server shipping a 1-line merged options.txt and verify player settings survive"):
        case.configure_server(
            connection_mode="HOLEPUNCH",
            overrides={
                "modpack": {"editable": ["options.txt"], "merge": ["options.txt"]},
                "groups": {
                    "main": {
                        "selection": "REQUIRED",
                        "from-server": ["options.txt", server_pack_rel],
                        "editable": ["options.txt"],
                        "merge": ["options.txt"],
                    }
                },
            },
        )
        case.stage_server_file(server_pack_rel, _resource_pack_bytes(case, title_button))
        case.stage_server_file(
            "options.txt",
            f"resourcePacks:{json.dumps(['...', server_pack_id], separators=(',', ':'))}\n".encode("utf-8"),
        )
        case.server.start()
        client.start(fast_timers=case.fast_timers)
        case.server.wait_ready(timeout=float(case.settings["timeouts"]["serverStartSeconds"]))
        bridge = client.wait_ready(timeout=float(case.settings["timeouts"]["clientStartSeconds"]))
        reloads_before = bridge.state().get("reloadCount", 0)
        log_before = len(client.game_log())
        bridge.connect(address)
        accept_certificate_and_confirm(case, bridge, check_layout=False)
        bridge.wait_until(
            lambda s: s.get("inWorld") or s.get("screenName") == "Restart",
            timeout=60.0,
            use_gui=False,
            desc="reach the world or restart prompt after merged install",
        )
        if bridge.state().get("screenName") == "Restart":
            bridge.click(Selector(role="button", key="automodpack.restart.cancel", enabled=True), timeout=15.0)
            bridge.wait_until(lambda s: s.get("screenName") != "Restart", timeout=30.0, use_gui=False, desc="leave restart prompt")
            bridge.connect(address)
        bridge.wait_in_world(timeout=120.0)
        # The reload waits for the join to finish, so Forge's registry sync never runs beside it.
        _wait_reload_done(bridge, reloads_before)
        assert bridge.state().get("inWorld"), "the deferred resource reload left the world"

        merged_options = client.read_game_file("options.txt")
        assert _options_value(merged_options, "guiScale:") == "1", "player guiScale was clobbered"
        assert _options_value(merged_options, "key_key.jump:") == "key.keyboard.u", "player keybind was clobbered"
        packs = json.loads(_options_value(merged_options, "resourcePacks:") or "[]")
        assert player_pack_id in packs, f"player resource pack missing: {packs}"
        assert server_pack_id in packs, f"server merged resource pack missing: {packs}"

        reload_lines = [line for line in client.game_log()[log_before:].splitlines() if "Reloading ResourceManager:" in line]
        assert len(reload_lines) == 1, f"the merged options.txt must reload resources exactly once: {reload_lines}"
        assert "server-merged-pack.zip" in reload_lines[0], f"the merged resource pack was not loaded: {reload_lines[0]}"

        bridge.disconnect()
        bridge.wait_screen("TitleScreen", timeout=30.0)
        bridge.wait_until(
            lambda g: any(b.get("text") == title_button for b in (g.get("buttons") or [])),
            timeout=120.0,
            desc=f"title button text from the merged resource pack {title_button!r}",
        )
        client.stop(force=False)
