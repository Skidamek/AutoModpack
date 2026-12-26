"""Power scenarios: fault-injection proxy, SIGKILL crash recovery, multi-client concurrency, and Windows NTFS."""
from __future__ import annotations

import hashlib
import json
import re
import secrets
import threading
import time

from ..bridge import Selector
from ..harness import TestCase
from ..mod_fixtures import valid_mod_jar_bytes
from . import (
    UPDATE_JOURNAL_REL,
    accept_certificate_and_confirm,
    minecraft_version,
    rcon_generate,
    scenario,
    start_through_restart,
    wait_for_client_file,
    wait_for_update_journal_settled,
)
from .atlas import _leave_restart, _open_timeline, _restore_and_watch


@scenario("fault-mid-transfer-drop", description="Drop TCP stream mid-transfer via FaultProxy and verify client recovery", groups=("faults",))
def fault_mid_transfer_drop(case: TestCase) -> None:
    marker_rel = "config/amp-fault-marker.txt"
    # Random hex stays ~32 KiB compressed, so the transfer itself crosses drop_after_bytes; repeated bytes compress below it.
    payload = secrets.token_hex(32768)

    with case.step("stage server with 64KiB payload behind a fault proxy on the modpack endpoint"):
        proxy_bind = "0.0.0.0" if case.provider.capabilities.name == "windows-vm" else "127.0.0.1"
        proxy = case.start_proxy("127.0.0.1", case.server.endpoint_port, bind_host=proxy_bind)
        proxy.set_fault(delay_ms=10, drop_after_bytes=4096, drop_once=True)
        case.configure_server(connection_mode="HTTP", overrides={"network": {"advertised-port": proxy.port}})
        case.stage_server_file(marker_rel, payload)

    with case.step("start server"):
        case.server.start()
        case.server.wait_ready(timeout=float(case.settings["timeouts"]["serverStartSeconds"]))

    client = case.client("default")
    with case.step("connect, lose the transfer mid-way, and recover"):
        client.start(fast_timers=case.fast_timers)
        bridge = client.wait_ready(timeout=float(case.settings["timeouts"]["clientStartSeconds"]))
        bridge.connect(f"{case.server.host}:{case.server.game_port}")
        accept_certificate_and_confirm(case, bridge, check_layout=False)
        wait_for_client_file(client, marker_rel, expected_text=payload, timeout=120.0)
        assert proxy.drops_triggered == 1, f"expected one dropped transfer, saw {proxy.drops_triggered}"

    with case.step("quit cleanly"):
        client.stop(force=False)


@scenario("fault-unwritable-name", description="A pack with a file name no client can write is refused with its reason and changes nothing", groups=("faults",))
def fault_unwritable_name(case: TestCase) -> None:
    marker_rel = "config/amp-unwritable-marker.txt"

    with case.step("serve a name that is legal on the server but leaves no room for the client's temporary file"):
        case.configure_server(connection_mode="HOLEPUNCH")
        case.stage_server_file(marker_rel, "must-not-land\n")
        case.stage_server_file("config/" + "n" * 240, "too long\n")
        case.server.start()
        case.server.wait_ready(timeout=float(case.settings["timeouts"]["serverStartSeconds"]))

    client = case.client("default")
    with case.step("join and be told why"):
        client.start(fast_timers=case.fast_timers)
        bridge = client.wait_ready(timeout=float(case.settings["timeouts"]["clientStartSeconds"]))
        bridge.connect(f"{case.server.host}:{case.server.game_port}")
        accept_certificate_and_confirm(case, bridge, check_layout=False)
        _wait_for_log(client, r"This (name|path) is too long", timeout=60.0)

    with case.step("nothing was installed or left owed"):
        assert not client.game_file_exists(marker_rel)
        assert not client.game_file_exists(UPDATE_JOURNAL_REL)
        client.stop(force=False)


@scenario("fault-sigkill-recovery", description="Hard-kill client with SIGKILL mid-session and verify clean recovery on relaunch", groups=("faults",))
def fault_sigkill_recovery(case: TestCase) -> None:
    marker_rel = "config/amp-crash-marker.txt"

    with case.step("stage and start server"):
        case.configure_server(connection_mode="HOLEPUNCH")
        case.stage_server_file(marker_rel, "crash-recovery-ok\n")
        case.server.start()
        case.server.wait_ready(timeout=float(case.settings["timeouts"]["serverStartSeconds"]))

    client = case.client("default")
    with case.step("boot client, begin connect, then SIGKILL"):
        client.start(fast_timers=case.fast_timers)
        bridge = client.wait_ready(timeout=float(case.settings["timeouts"]["clientStartSeconds"]))
        bridge.connect(f"{case.server.host}:{case.server.game_port}")
        client.stop(force=True)

    with case.step("relaunch after SIGKILL and verify full sync succeeds"):
        client.start(fast_timers=case.fast_timers)
        bridge = client.wait_ready(timeout=float(case.settings["timeouts"]["clientStartSeconds"]))
        bridge.connect(f"{case.server.host}:{case.server.game_port}")
        accept_certificate_and_confirm(case, bridge, check_layout=False)
        wait_for_client_file(client, marker_rel, expected_text="crash-recovery-ok\n", timeout=120.0)
        client.stop(force=False)


@scenario("multi-client", description="Sync two concurrent clients simultaneously against one server", groups=("faults", "concurrency"))
def multi_client(case: TestCase) -> None:
    marker_rel = "config/amp-multi-marker.txt"
    marker_val = "multi-client-ok\n"

    with case.step("stage and start server"):
        case.configure_server(connection_mode="HOLEPUNCH")
        case.stage_server_file(marker_rel, marker_val)
        case.server.start()
        case.server.wait_ready(timeout=float(case.settings["timeouts"]["serverStartSeconds"]))

    alpha = case.client("alpha")
    beta = case.client("beta")
    errors: list[Exception] = []

    def _sync_one(cli):
        try:
            cli.start(fast_timers=case.fast_timers)
            bridge = cli.wait_ready(timeout=float(case.settings["timeouts"]["clientStartSeconds"]))
            bridge.connect(f"{case.server.host}:{case.server.game_port}")
            accept_certificate_and_confirm(case, bridge, check_layout=False)
            wait_for_client_file(cli, marker_rel, expected_text=marker_val, timeout=120.0)
            cli.stop(force=False)
        except Exception as e:
            errors.append(e)

    with case.step("sync alpha and beta concurrently"):
        t1 = threading.Thread(target=_sync_one, args=(alpha,))
        t2 = threading.Thread(target=_sync_one, args=(beta,))
        t1.start()
        t2.start()
        t1.join()
        t2.join()
        if errors:
            raise errors[0]


@scenario(
    "windows-locked-self-update",
    description="A pending self-update whose superseded jar is locked must boot, then let the helper finish after exit",
    groups=("windows", "faults"),
    requires_windows_ntfs=True,
)
def windows_locked_self_update(case: TestCase) -> None:
    """A helper that never finished leaves the swap owed; the next boot runs the old jar and hands the swap on."""
    current_rel = f"mods/{case.artifact.name}"
    target_rel = "mods/automodpack-next.jar"
    target_bytes = valid_mod_jar_bytes({"modId": "amp_selfupdate_target", "version": "1.0.0", "marker": "target"}, case.target.minecraft)
    target_sha1 = hashlib.sha1(target_bytes).hexdigest()
    current_sha1 = hashlib.sha1(case.artifact.read_bytes()).hexdigest()
    record_rel = "automodpack/self-update.json"

    client = case.client("default")
    with case.step("boot the client and seed a pending self-update whose current jar is the running one"):
        client.start(fast_timers=case.fast_timers)
        bridge = client.wait_ready(timeout=float(case.settings["timeouts"]["clientStartSeconds"]))
        assert bridge.state().get("screenName") == "TitleScreen"
        client.write_game_file(f"automodpack/objects/{target_sha1[:2]}/{target_sha1[2:]}", target_bytes)
        record = {
            "currentPath": current_rel,
            "targetPath": target_rel,
            "targetSha1": target_sha1,
            "targetSize": len(target_bytes),
            "currentSha1": current_sha1,
        }
        client.write_game_file(record_rel, json.dumps(record).encode("utf-8"))

    with case.step("quit the client with the record pending, as a helper that never finished left it"):
        client.stop(force=False)

    with case.step("relaunch: the locked running jar must not crash the boot"):
        client.start(fast_timers=case.fast_timers)
        bridge = client.wait_ready(timeout=float(case.settings["timeouts"]["clientStartSeconds"]))
        assert bridge.state().get("screenName") == "TitleScreen"
        assert client.game_file_exists(current_rel), "the superseded jar must still be present while the game runs"
        assert client.game_file_exists(record_rel), "the pending record must survive a boot that cannot replace the running jar"
        assert not client.game_file_exists(target_rel), "a second AutoModpack jar beside the running one would end a Forge launch"
        game_log = client.game_log()
        assert "cannot replace its superseded jar" in game_log, f"the deferred swap must be logged loudly; log tail:\n{game_log[-4000:]}"

    with case.step("quit and let the detached helper finish the swap"):
        client.stop(force=False)
        deadline = time.monotonic() + 180.0
        while time.monotonic() < deadline:
            if not client.game_file_exists(current_rel) and not client.game_file_exists(record_rel):
                break
            time.sleep(0.5)
        else:
            raise TimeoutError("the helper did not replace the superseded AutoModpack jar after the game exited")
        assert client.game_file_exists(target_rel), "the installed target jar must remain after the swap"
        helper_log = client.read_game_file("automodpack/helper/last-helper-run.log") or ""
        assert "Pending update transaction recovered" in helper_log, f"the helper must report the completed recovery; log tail:\n{helper_log[-4000:]}"


@scenario(
    "windows-ntfs-locks",
    description="Install a file at the longest default Windows path while another process holds a file in the same folder, beside a junction",
    groups=("windows",),
    requires_windows_ntfs=True,
)
def windows_ntfs_locks(case: TestCase) -> None:
    """Runs on native Windows or inside the KVM Windows VM worker with real NTFS semantics."""
    marker_rel = "config/amp-win-ntfs-marker.txt"
    held_rel = "config/amp-lock-target.txt"
    client = case.client("win")
    # The longest path a client accepts without LongPathsEnabled: 259 characters, less the 25 its temp name adds and the
    # folder of the pack's own copy.
    room = 259 - 25 - len("/automodpack/client/active") - len(str(getattr(client, "_guest_game_dir", client.game_dir)))
    deep_rel = "config/" + "a" * 80 + "/"
    deep_rel += "b" * (room - len("/" + deep_rel + ".txt")) + ".txt"

    with case.step("stage server with nested Windows NTFS paths"):
        case.configure_server(connection_mode="HOLEPUNCH")
        case.stage_server_file(marker_rel, "win-ntfs-ok\n")
        case.stage_server_file(deep_rel, "deep-path-ok\n")
        case.server.start()
        case.server.wait_ready(timeout=float(case.settings["timeouts"]["serverStartSeconds"]))

    with case.step("hold a player's file exclusively and create an NTFS junction"):
        client.write_game_file(held_rel, b"locked-by-av\n")
        lock_id = client.hold_file_lock(held_rel) if hasattr(client, "hold_file_lock") else None
        if hasattr(client, "create_junction"):
            client.write_game_file("config/junction-src/probe.txt", b"junction-ok\n")
            client.create_junction("config/junction-link", "config/junction-src")
            assert client.read_game_file("config/junction-link/probe.txt") == "junction-ok\n"

    with case.step("sync the longest path while the lock is held"):
        client.start(fast_timers=case.fast_timers)
        bridge = client.wait_ready(timeout=float(case.settings["timeouts"]["clientStartSeconds"]))
        bridge.connect(f"{case.server.host}:{case.server.game_port}")
        accept_certificate_and_confirm(case, bridge, check_layout=False)
        wait_for_client_file(client, marker_rel, expected_text="win-ntfs-ok\n", timeout=120.0)
        wait_for_client_file(client, deep_rel, expected_text="deep-path-ok\n", timeout=30.0)
        wait_for_update_journal_settled(client)
        if lock_id is not None:
            client.release_file_lock(lock_id)
        assert client.read_game_file(held_rel) == "locked-by-av\n", "the held file must survive the sync"
        client.stop(force=False)


def _wait_for_log(client, pattern: str, timeout: float) -> str:
    deadline = time.monotonic() + timeout
    log = ""
    while time.monotonic() < deadline:
        log = client.game_log()
        if re.search(pattern, log):
            return log
        time.sleep(1.0)
    raise TimeoutError(f"the client log never matched {pattern!r}; log tail:\n{log[-4000:]}")


@scenario(
    "windows-held-boot-replay",
    description="A live pack jar held by another process defers the update and names the holder, then applies once the hold is released",
    groups=("windows", "characterize"),
    requires_windows_ntfs=True,
)
def windows_held_boot_replay(case: TestCase) -> None:
    """The deferral names the held jar; the journal stays for replay, and the next launch after release applies it."""
    marker_rel = "config/amp-held-boot-marker.txt"
    mod_filename = "amp-held-live.jar"
    v1_marker = "held-v1\n"
    v2_marker = "held-v2\n"

    with case.step("stage an editable pack jar and a marker, then install generation v1"):
        case.configure_server(
            connection_mode="HOLEPUNCH",
            overrides={"modpack": {"editable": [f"mods/{mod_filename}"]}},
        )
        case.stage_server_file(marker_rel, v1_marker)
        case.stage_server_mod(mod_filename, {"modId": "amp_held_live", "version": "1.0.0", "marker": "v1"})
        case.server.start()
        client = case.client("default")
        client.start(fast_timers=case.fast_timers)
        case.server.wait_ready(timeout=float(case.settings["timeouts"]["serverStartSeconds"]))
        bridge = client.wait_ready(timeout=float(case.settings["timeouts"]["clientStartSeconds"]))
        bridge.connect(f"{case.server.host}:{case.server.game_port}")
        accept_certificate_and_confirm(case, bridge, check_layout=False)
        wait_for_client_file(client, marker_rel, expected_text=v1_marker, timeout=150.0)
        wait_for_update_journal_settled(client)
        assert client.game_file_exists(f"mods/{mod_filename}"), "the editable pack jar must live in the game mods directory"
        client.stop(force=False)

    with case.step("publish v2 replacing the pack-owned live jar and the marker"):
        case.stage_server_mod(mod_filename, {"modId": "amp_held_live", "version": "2.0.0", "marker": "v2"})
        case.stage_server_file(marker_rel, v2_marker)
        rcon_generate(case)

    with case.step("hold the live jar from a reader process, join, and see the update defer naming it"):
        reader = client.hold_file_for_reading(f"mods/{mod_filename}")
        client.start(fast_timers=case.fast_timers)
        bridge = client.wait_ready(timeout=float(case.settings["timeouts"]["clientStartSeconds"]))
        bridge.connect(f"{case.server.host}:{case.server.game_port}")
        accept_certificate_and_confirm(case, bridge, check_layout=False)
        log = _wait_for_log(client, "waiting for the detached update helper to finish", timeout=150.0)
        assert mod_filename in log, f"the deferral did not name the held jar; log tail:\n{log[-4000:]}"
        assert client.game_file_exists(UPDATE_JOURNAL_REL), "the deferred update must keep its journal for replay"
        client.stop(force=True)

    with case.step("relaunch while still held: preload defers again and keeps the journal"):
        client.start(fast_timers=case.fast_timers)
        log = _wait_for_log(client, "deferred restart|booting as installed", timeout=240.0)
        assert client.game_file_exists(UPDATE_JOURNAL_REL), f"a held boot must not drop the journal; log tail:\n{log[-4000:]}"
        client.stop(force=True)

    with case.step("release the hold and relaunch to apply v2"):
        client.kill_reader(reader)
        bridge, _ = start_through_restart(case, client)
        bridge.connect(f"{case.server.host}:{case.server.game_port}")
        accept_certificate_and_confirm(case, bridge, check_layout=False)
        wait_for_client_file(client, marker_rel, expected_text=v2_marker, timeout=150.0)
        wait_for_update_journal_settled(client)
        assert not client.game_file_exists(UPDATE_JOURNAL_REL), "the applied update must retire its journal"
        client.stop(force=False)


@scenario(
    "stacked-changes",
    description="Update, undo, rejoin and restore one file in one session while Windows may hold the loaded pack mod: a restart gives what restarting after each would",
    groups=("windows",),
)
def stacked_changes(case: TestCase) -> None:
    marker_rel = "config/amp-stacked.txt"
    pack_jar = "automodpack/client/active/mods/amp-stacked.jar"
    own_jar = "mods/amp-own.jar"
    # Fabric and NeoForge 21.10+ open mods with JarFile, which Windows locks; older NeoForge and Forge open them with NIO, which lets them be replaced.
    locks_mods = case.target.loader == "fabric" or case.target.loader == "neoforge" and minecraft_version(case.target) >= (1, 21, 10)
    held = case.provider.capabilities.os_family == "windows" and locks_mods
    client = case.client("default")

    def publish(version: int) -> None:
        case.stage_server_mod("amp-stacked.jar", {"modId": "amp_stacked", "version": f"{version}.0.0", "marker": f"v{version}"})
        case.stage_server_file(marker_rel, f"v{version}\n")

    def join(bridge) -> None:
        bridge.connect(f"{case.server.host}:{case.server.game_port}")
        accept_certificate_and_confirm(case, bridge, check_layout=False)
        bridge.wait_until(lambda s: s.get("screenName") == "Restart", timeout=150.0, use_gui=False, desc="the change asks for a restart")

    def assert_waits_when_held(change: str) -> None:
        waiting = client.game_file_exists(UPDATE_JOURNAL_REL)
        assert waiting == held, f"{change}: the loaded pack mod is {'held' if held else 'free'}, but its files {'wait' if waiting else 'do not wait'}"

    with case.step("install v1 over a mod of the player's and load it"):
        case.configure_server(connection_mode="HOLEPUNCH", overrides={"modpack": {"name": "Stacked SMP"}})
        publish(1)
        client.write_game_file(own_jar, valid_mod_jar_bytes({"modId": "amp_own", "version": "1.0.0", "marker": "own"}, minecraft_version=case.target.minecraft))
        case.server.start()
        client.start(fast_timers=case.fast_timers)
        case.server.wait_ready(timeout=float(case.settings["timeouts"]["serverStartSeconds"]))
        join(client.wait_ready(timeout=float(case.settings["timeouts"]["clientStartSeconds"])))
        client.stop(force=False)
        bridge, _ = start_through_restart(case, client)
        assert client.read_game_file(marker_rel) == "v1\n"

    with case.step("update to v2, undo everything and join again without a restart"):
        publish(2)
        rcon_generate(case)
        join(bridge)
        assert_waits_when_held("update")
        _open_timeline(bridge)
        _restore_and_watch(bridge, "Before Stacked SMP")
        assert_waits_when_held("undo")
        assert not client.game_file_exists(marker_rel), "the undo left the pack's config behind"
        assert client.game_file_exists(own_jar)
        _leave_restart(bridge)
        join(bridge)
        assert client.read_game_file(marker_rel) == "v2\n"
        client.stop(force=False)

    with case.step("the restart runs v2"):
        bridge, _ = start_through_restart(case, client)
        wait_for_update_journal_settled(client)
        assert client.read_game_file(marker_rel) == "v2\n"
        assert client.game_file_exists(pack_jar) and client.game_file_exists(own_jar)

    with case.step("update to v3, undo everything and bring one file of v1 back, then restart into the game before the pack with that file"):
        publish(3)
        rcon_generate(case)
        join(bridge)
        assert_waits_when_held("update")
        _open_timeline(bridge)
        _restore_and_watch(bridge, "Before Stacked SMP")
        assert_waits_when_held("undo")
        _open_timeline(bridge)
        installed = Selector(role="other", text="Stacked SMP installed")
        bridge.click(installed, timeout=15.0)
        bridge.click(installed, timeout=15.0)
        bridge.wait_screen("ChangeBrowserScreen", timeout=30.0)
        bridge.click(Selector(role="other", text=marker_rel), timeout=15.0)
        bridge.click(Selector(role="button", key="automodpack.browser.restoreFile", enabled=True), timeout=15.0)
        bridge.wait_screen("StateHistoryScreen", timeout=30.0)
        assert client.read_game_file(marker_rel) == "v1\n", "a restored file is there right away"
        assert_waits_when_held("restored file")
        client.stop(force=False)
        start_through_restart(case, client)
        wait_for_update_journal_settled(client)
        assert client.read_game_file(marker_rel) == "v1\n", "the restart dropped the restored file"
        assert not client.game_file_exists(pack_jar), "the pack came back after its undo"
        assert client.game_file_exists(own_jar)
        client.stop(force=False)
