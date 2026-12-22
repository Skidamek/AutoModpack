"""Upgrade a real rc.7 install: an rc.7 server and client build state, then both swap to the current jar."""
from __future__ import annotations

import json
import random
import shutil
import subprocess
import sys
import time
from pathlib import Path
from typing import Any, Callable

from filelock import FileLock

from ..bridge import Selector, select_elements
from ..config import REPO_ROOT, shared_cache_root
from ..harness import TestCase
from . import scenario, start_through_restart, wait_for_client_file, wait_for_tls_fingerprint

_TAG = "v5.0.0-rc.7"
_PACK_DIR = "automodpack/host-modpack/main/config/amp-upgrade"
_MARKER = "config/amp-upgrade/marker.txt"
_EDITABLE = "config/amp-upgrade/editable.txt"
_TIMELINE = "automodpack/client/state-history/journal.jsonl"
_LOCAL_EDIT = "player-edit\n"
_RC7_SETTLE_SECONDS = 6.0


def legacy_autotest_jar(tag: str) -> Path:
    """The autotest build of a shipped tag, built once into the shared cache; released jars carry no test bridge."""
    out = shared_cache_root() / "legacy" / tag / "automodpack-autotest.jar"
    out.parent.mkdir(parents=True, exist_ok=True)
    with FileLock(str(out.parent / ".build.lock")):
        if out.is_file():
            return out
        src = out.parent / "src"
        subprocess.run(["git", "-C", str(REPO_ROOT), "worktree", "remove", "--force", str(src)], capture_output=True)
        shutil.rmtree(src, ignore_errors=True)
        subprocess.run(["git", "-C", str(REPO_ROOT), "worktree", "add", "--detach", str(src), tag], check=True, capture_output=True)
        try:
            gradlew = src / ("gradlew.bat" if sys.platform.startswith("win") else "gradlew")
            subprocess.run([str(gradlew), "build", "-Pautomodpack.autotest", "-x", "test", "-q"], cwd=src, check=True)
            jar = next((src / "merged").glob("automodpack-*.jar"))
            tmp = out.with_suffix(".tmp")
            shutil.copy2(jar, tmp)
            tmp.replace(out)
        finally:
            subprocess.run(["git", "-C", str(REPO_ROOT), "worktree", "remove", "--force", str(src)], capture_output=True)
    return out


class _StaleScreen(RuntimeError):
    """The screen changed between reading the GUI and acting on it."""


class _LegacyBridge:
    """rc.7's file bridge: a request goes in bridge-command.json and its answer comes back in bridge-response.json."""

    def __init__(self, client):
        self.client = client
        self.dir = client.game_dir / "automodpack" / "autotest"

    def wait_ready(self, timeout: float) -> None:
        state = self.dir / "bridge-state.json"
        deadline = time.monotonic() + timeout
        while time.monotonic() < deadline:
            if not self.client.alive():
                raise RuntimeError(f"rc.7 client exited early\n--- log tail ---\n{self.client.logs(60)}")
            if state.is_file() and '"ready"' in state.read_text(encoding="utf-8"):
                return
            time.sleep(0.1)
        raise TimeoutError(f"rc.7 client bridge was not ready within {timeout:.0f}s\n--- log tail ---\n{self.client.logs(60)}")

    def call(self, op: str, timeout: float = 30.0, **payload: Any) -> dict:
        self.dir.mkdir(parents=True, exist_ok=True)
        cmd = self.dir / "bridge-command.json"
        rsp = self.dir / "bridge-response.json"
        rsp.unlink(missing_ok=True)
        tmp = cmd.with_suffix(".tmp")
        tmp.write_text(json.dumps({"token": self.client.token, "op": op, **payload}), encoding="utf-8")
        tmp.replace(cmd)
        deadline = time.monotonic() + timeout
        while time.monotonic() < deadline:
            if rsp.exists():
                data = json.loads(rsp.read_text(encoding="utf-8"))
                rsp.unlink(missing_ok=True)
                if not data.get("ok"):
                    error = _StaleScreen if data.get("code") == "stale_screen" else RuntimeError
                    raise error(f"rc.7 bridge {op} failed: {data.get('error', data)}")
                return data
            time.sleep(random.uniform(0.03, 0.07))
        raise TimeoutError(f"rc.7 bridge did not answer {op} within {timeout:.0f}s")

    def wait(self, predicate: Callable[[dict], Any], timeout: float, desc: str) -> dict:
        deadline = time.monotonic() + timeout
        gui: dict = {}
        while time.monotonic() < deadline:
            gui = self.call("gui")
            if predicate(gui):
                return gui
            time.sleep(0.2)
        raise TimeoutError(f"rc.7 client: {desc} not reached within {timeout:.0f}s; screen={gui.get('screenClass')!r}")

    def act(self, op: str, sel: Selector, timeout: float, desc: str, **payload: Any) -> None:
        deadline = time.monotonic() + timeout
        while True:
            gui = self.wait(lambda g: select_elements(g, sel), max(1.0, deadline - time.monotonic()), desc)
            try:
                self.call(op, id=select_elements(gui, sel)[sel.index]["id"], screenRevision=gui["screenRevision"], **payload)
                return
            except _StaleScreen:
                if time.monotonic() >= deadline:
                    raise


def _screen(gui: dict, name: str) -> bool:
    return str(gui.get("screenClass") or "").endswith("." + name)


def _install_jar(mods_dir: Path, jar: Path) -> None:
    for old in mods_dir.glob("automodpack-*.jar"):
        old.unlink()
    shutil.copy2(jar, mods_dir / jar.name)


def _rc7_boot(case: TestCase, client) -> _LegacyBridge:
    # rc.7 reverse-resolves the literal IP it reached to localhost and resolves that again, which Java 17 answers with
    # ::1 where the server does not listen. Fixed since; IPv4-only keeps rc.7 on the server's loopback.
    client.start(fast_timers=case.fast_timers, extra_jvm_args=["-Djava.net.preferIPv4Stack=true"])
    bridge = _LegacyBridge(client)
    bridge.wait_ready(float(case.settings["timeouts"]["clientStartSeconds"]))
    # rc.7 reports ready before Minecraft has a title screen, and a join started then is replaced by that screen.
    # Fabric shows the runtime name, which rc.7 does not map back.
    bridge.wait(lambda g: str(g.get("screenClass") or "").endswith((".TitleScreen", ".class_442")), 60.0, "title screen")
    time.sleep(_RC7_SETTLE_SECONDS)
    return bridge


def _rc7_quit(client, bridge: _LegacyBridge) -> None:
    bridge.call("quit")
    client.wait_exit(timeout=60.0)
    client.stop(force=False)


def _publish(case: TestCase, marker: str) -> None:
    case.stage_server_file(f"{_PACK_DIR}/marker.txt", marker)


def _timeline(client) -> list[int]:
    """The timeline's snapshot sequence numbers; the upgrade rewrites rc.7 lines into the current schema."""
    text = client.read_game_file(_TIMELINE) or ""
    return [json.loads(line)["seq"] for line in text.splitlines() if line.strip()]


@scenario(
    "rc7-client-upgrade",
    description="An rc.7 server and client sync, update and keep a player edit, then both upgrade: trust, files, timeline and rollback carry over",
    groups=("release",),
    targets=("1.21.1-fabric", "1.20.1-forge"),
)
def rc7_client_upgrade(case: TestCase) -> None:
    timeouts = case.settings["timeouts"]
    rc7 = legacy_autotest_jar(_TAG)
    case.use_server_artifact(rc7)
    client = case.client("default")
    client.artifact = rc7
    address = f"{case.server.host}:{case.server.game_port}"

    with case.step("rc.7: install the pack through the trust and first-connection prompts"):
        _publish(case, "v1\n")
        case.stage_server_file(f"{_PACK_DIR}/editable.txt", "server-default\n")
        case.stage_server_mod("amp-upgrade-mod.jar", {"modId": "amp_upgrade_mod", "version": "1.0.0", "marker": "upgrade"})
        case.server.start()
        bridge = _rc7_boot(case, client)
        case.server.wait_ready(timeout=float(timeouts["serverStartSeconds"]))
        fingerprint = wait_for_tls_fingerprint(case)
        bridge.call("connect", host=address)
        bridge.act("text", Selector(role="textfield"), 120.0, "certificate prompt", text=fingerprint)
        bridge.act("click", Selector(role="button", key="automodpack.validation.verify", enabled=True), 20.0, "verify button")
        bridge.wait(lambda g: _screen(g, "PackConfirmScreen"), 90.0, "first-connection prompt")
        if select_elements(bridge.call("gui"), Selector(key="automodpack.confirm.ack")):
            bridge.act("click", Selector(key="automodpack.confirm.ack", enabled=True), 30.0, "unverified acknowledgement")
        bridge.act("click", Selector(role="button", key="automodpack.firstConnect.download", enabled=True), 30.0, "download unlock")
        bridge.act("click", Selector(role="button", key="automodpack.restart.confirm", enabled=True), 300.0, "restart prompt")
        client.wait_exit(timeout=60.0)
        client.stop(force=False)
        wait_for_client_file(client, _MARKER, expected_text="v1\n", timeout=10.0)

    with case.step("rc.7: play, edit the editable config, then take a launch update that keeps the edit"):
        bridge = _rc7_boot(case, client)
        bridge.call("connect", host=address)
        bridge.wait(lambda g: g.get("screenClass") is None, 120.0, "in world")
        case.server.wait_for_log(r"amp_default joined the game", timeout=60.0)
        _rc7_quit(client, bridge)
        client.write_game_file(_EDITABLE, _LOCAL_EDIT.encode())
        _publish(case, "v2\n")
        assert case.server.rcon("automodpack generate").returncode == 0
        bridge = _rc7_boot(case, client)
        wait_for_client_file(client, _MARKER, expected_text="v2\n", timeout=60.0)
        assert client.read_game_file(_EDITABLE) == _LOCAL_EDIT, "rc.7 lost the player's edit"
        _rc7_quit(client, bridge)
        rc7_timeline = _timeline(client)
        assert len(rc7_timeline) >= 2, f"rc.7 should have recorded the install and the update: {rc7_timeline}"

    with case.step("upgrade the server and the client to the current jar"):
        case.server.stop(force=False)
        _install_jar(case.server.server_dir / "mods", case.artifact)
        _install_jar(client.game_dir / "mods", case.artifact)
        client.artifact = case.artifact
        case.server.start()
        case.server.wait_ready(timeout=float(timeouts["serverStartSeconds"]))
        assert wait_for_tls_fingerprint(case) == fingerprint, "the upgraded server changed its certificate"
        bridge, _ = start_through_restart(case, client)
        aside = [p.relative_to(client.game_dir).as_posix() for p in (client.game_dir / "automodpack").rglob("*.corrupt-*")]
        assert not aside, f"the upgrade set rc.7 state aside as corrupt: {aside}"
        assert client.read_game_file(_MARKER) == "v2\n"
        assert client.read_game_file(_EDITABLE) == _LOCAL_EDIT, "the upgrade lost the player's edit"
        timeline = _timeline(client)
        assert timeline[: len(rc7_timeline)] == rc7_timeline, f"the upgrade lost rc.7 snapshots: {rc7_timeline} -> {timeline}"

    with case.step("join with the kept trust and pack, without a prompt or a download"):
        bridge.connect(address)
        deadline = time.monotonic() + 120.0
        while not bridge.state().get("inWorld"):
            name = bridge.state().get("screenName")
            assert name not in ("FingerprintVerificationScreen", "PackConfirmScreen", "UpdatePreviewScreen", "JoinMultiplayerScreen"), f"the upgraded client stopped on {name}"
            assert time.monotonic() < deadline, f"did not reach the world; screen={name!r}"
            time.sleep(0.1)
        assert client.read_game_file(_MARKER) == "v2\n"

    with case.step("roll back to the rc.7 v1 install, keeping the player's edit"):
        bridge.disconnect()
        bridge.wait_screen("TitleScreen", timeout=30.0)
        bridge.click(Selector(role="button", key="menu.multiplayer", enabled=True), timeout=15.0)
        bridge.wait_screen("JoinMultiplayerScreen", timeout=30.0)
        bridge.click(Selector(role="button", key="automodpack.packManager.button", enabled=True), timeout=15.0)
        bridge.wait_screen("InstalledModpacksScreen", timeout=30.0)
        bridge.click(Selector(role="other", text=address), timeout=15.0)
        bridge.wait_screen("ModpackSettingsScreen", timeout=30.0)
        bridge.click(Selector(role="button", key="automodpack.management.history", enabled=True), timeout=15.0)
        bridge.wait_screen("ContentHistoryScreen", timeout=30.0)
        bridge.wait_until(lambda g: len(select_elements(g, Selector(role="other", text="Updated"))) >= 2, timeout=20.0, desc="both rc.7 generations listed")
        bridge.click(Selector(role="other", text="You had this"), timeout=15.0)
        bridge.wait_screen("ChangeBrowserScreen", timeout=30.0)
        bridge.click(Selector(role="button", key="automodpack.history.restore", enabled=True), timeout=15.0)
        bridge.wait_screen("UpdatePreviewScreen", timeout=60.0)
        bridge.click(Selector(role="button", key="automodpack.update.rollbackApply", enabled=True), timeout=15.0)
        wait_for_client_file(client, _MARKER, expected_text="v1\n", timeout=120.0)
        assert client.read_game_file(_EDITABLE) == _LOCAL_EDIT, "the rollback lost the player's edit"
        client.stop(force=False)
