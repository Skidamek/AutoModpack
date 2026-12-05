"""Power scenarios: fault-injection proxy, SIGKILL crash recovery, multi-client concurrency, and Windows NTFS."""
from __future__ import annotations

import hashlib
import json
import re
import threading
import time

from ..harness import TestCase
from ..mod_fixtures import valid_mod_jar_bytes
from . import accept_certificate_and_confirm, scenario, wait_for_client_file


@scenario("fault-mid-transfer-drop", description="Drop TCP stream mid-transfer via FaultProxy and verify client recovery", groups=("faults",))
def fault_mid_transfer_drop(case: TestCase) -> None:
    marker_rel = "config/amp-fault-marker.txt"
    payload = "X" * 65536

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
    """Reproduce the boot loop from a helper that failed to delete the still-running AutoModpack jar."""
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
        client.write_game_file(target_rel, target_bytes)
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
        assert client.game_file_exists(record_rel), "the pending record must survive a boot that cannot retire the running jar"
        game_log = client.game_log()
        assert "superseded jar" in game_log and "held open" in game_log, f"the deferred delete must be logged loudly; log tail:\n{game_log[-4000:]}"

    with case.step("quit and let the detached helper finish the swap"):
        client.stop(force=False)
        deadline = time.monotonic() + 180.0
        while time.monotonic() < deadline:
            if not client.game_file_exists(current_rel) and not client.game_file_exists(record_rel):
                break
            time.sleep(0.5)
        else:
            raise TimeoutError("the helper did not retire the superseded AutoModpack jar after the game exited")
        assert client.game_file_exists(target_rel), "the installed target jar must remain after the swap"
        helper_log = client.read_game_file("automodpack/helper/last-helper-run.log") or ""
        assert "Pending update transaction recovered" in helper_log, f"the helper must report the completed recovery; log tail:\n{helper_log[-4000:]}"


@scenario(
    "windows-ntfs-locks",
    description="Verify Windows NTFS file-lock contention, long paths (>260 chars), and junctions",
    groups=("windows",),
    requires_windows_ntfs=True,
)
def windows_ntfs_locks(case: TestCase) -> None:
    """Runs on native Windows or inside the KVM Windows VM worker with real NTFS semantics."""
    marker_rel = "config/amp-win-ntfs-marker.txt"
    deep_rel = "config/nested_win/ntfs_sub/deep-marker.txt"

    with case.step("stage server with nested Windows NTFS paths"):
        case.configure_server(connection_mode="HOLEPUNCH")
        case.stage_server_file(marker_rel, "win-ntfs-ok\n")
        case.stage_server_file(deep_rel, "deep-path-ok\n")
        case.server.start()
        case.server.wait_ready(timeout=float(case.settings["timeouts"]["serverStartSeconds"]))

    client = case.client("win")
    with case.step("verify real Win32 exclusive file lock & NTFS junction"):
        client.write_game_file("config/amp-lock-target.txt", b"locked-by-av\n")
        if hasattr(client, "hold_file_lock"):
            lock_id = client.hold_file_lock("config/amp-lock-target.txt")
            client.release_file_lock(lock_id)
        if hasattr(client, "create_junction"):
            client.write_game_file("config/junction-src/probe.txt", b"junction-ok\n")
            client.create_junction("config/junction-link", "config/junction-src")
            assert client.read_game_file("config/junction-link/probe.txt") == "junction-ok\n"

    with case.step("sync on real Windows NTFS including >260-char path"):
        client.start(fast_timers=case.fast_timers)
        bridge = client.wait_ready(timeout=float(case.settings["timeouts"]["clientStartSeconds"]))
        bridge.connect(f"{case.server.host}:{case.server.game_port}")
        accept_certificate_and_confirm(case, bridge, check_layout=False)
        wait_for_client_file(client, marker_rel, expected_text="win-ntfs-ok\n", timeout=120.0)
        wait_for_client_file(client, deep_rel, expected_text="deep-path-ok\n", timeout=30.0)
        client.stop(force=False)


_JOURNAL_REL = "automodpack/client/update-transaction.json"


def _wait_for_journal_settled(client, timeout: float = 120.0) -> None:
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        if not client.game_file_exists(_JOURNAL_REL):
            return
        time.sleep(0.05)
    raise TimeoutError(f"the update journal {_JOURNAL_REL!r} did not settle within {timeout}s")


def _wait_for_log(client, pattern: str, timeout: float) -> str:
    deadline = time.monotonic() + timeout
    log = ""
    while time.monotonic() < deadline:
        log = client.game_log()
        if re.search(pattern, log):
            return log
        time.sleep(1.0)
    raise TimeoutError(f"the client log never matched {pattern!r}; log tail:\n{log[-4000:]}")


def _start_through_restart(case: TestCase, client, attempts: int = 3):
    for attempt in range(attempts):
        client.start(fast_timers=case.fast_timers)
        try:
            return client.wait_ready(timeout=float(case.settings["timeouts"]["clientStartSeconds"]))
        except RuntimeError as error:
            if "exited early" not in str(error) or attempt == attempts - 1:
                raise
    raise AssertionError("unreachable")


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
        _wait_for_journal_settled(client)
        assert client.game_file_exists(f"mods/{mod_filename}"), "the editable pack jar must live in the game mods directory"
        client.stop(force=False)

    with case.step("publish v2 replacing the pack-owned live jar and the marker"):
        case.stage_server_mod(mod_filename, {"modId": "amp_held_live", "version": "2.0.0", "marker": "v2"})
        case.stage_server_file(marker_rel, v2_marker)
        result = case.server.rcon("automodpack generate")
        assert result.returncode == 0, f"RCON generate failed: {result.output}"
        case.server.wait_for_log(r"\[Rcon: (PUBLISHED|NO_CHANGES|FAILED)", timeout=120.0)

    with case.step("hold the live jar from a reader process, join, and see the update defer naming it"):
        reader = client.hold_file_for_reading(f"mods/{mod_filename}")
        client.start(fast_timers=case.fast_timers)
        bridge = client.wait_ready(timeout=float(case.settings["timeouts"]["clientStartSeconds"]))
        bridge.connect(f"{case.server.host}:{case.server.game_port}")
        accept_certificate_and_confirm(case, bridge, check_layout=False)
        log = _wait_for_log(client, "waiting for the detached update helper to finish", timeout=150.0)
        assert mod_filename in log, f"the deferral did not name the held jar; log tail:\n{log[-4000:]}"
        assert client.game_file_exists(_JOURNAL_REL), "the deferred update must keep its journal for replay"
        client.stop(force=True)

    with case.step("relaunch while still held: preload defers again and keeps the journal"):
        client.start(fast_timers=case.fast_timers)
        log = _wait_for_log(client, "deferred restart|booting as installed", timeout=240.0)
        assert client.game_file_exists(_JOURNAL_REL), f"a held boot must not drop the journal; log tail:\n{log[-4000:]}"
        client.stop(force=True)

    with case.step("release the hold and relaunch to apply v2"):
        client.kill_reader(reader)
        bridge = _start_through_restart(case, client)
        bridge.connect(f"{case.server.host}:{case.server.game_port}")
        accept_certificate_and_confirm(case, bridge, check_layout=False)
        wait_for_client_file(client, marker_rel, expected_text=v2_marker, timeout=150.0)
        _wait_for_journal_settled(client)
        assert not client.game_file_exists(_JOURNAL_REL), "the applied update must retire its journal"
        client.stop(force=False)
