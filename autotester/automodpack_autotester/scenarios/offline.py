"""Fast client-only offline scenarios (zero server boot)."""
from __future__ import annotations

import json
import time
from pathlib import Path

from ..bridge import BridgeError, Selector, select_elements
from ..harness import TestCase
from ..mod_fixtures import valid_mod_jar_bytes
from . import scenario


@scenario("offline-smoke", description="Fastest smoke test: boot client with AutoModpack, verify bridge & TitleScreen", groups=("offline", "smoke"))
def offline_smoke(case: TestCase) -> None:
    client = case.client("default")
    with case.step("boot client offline"):
        client.start(fast_timers=case.fast_timers)
        bridge = client.wait_ready(timeout=float(case.settings["timeouts"]["clientStartSeconds"]))

    with case.step("verify TitleScreen and clean layout"):
        st = bridge.state()
        assert st.get("ready") is True
        assert st.get("screenName") == "TitleScreen", f"Expected TitleScreen, got {st.get('screenName')!r}"
        bridge.assert_layout_clean()

    with case.step("quit cleanly"):
        client.stop(force=False)


@scenario("offline-mod-fixture", description="Boot client with a cross-loader mod fixture and verify clean load", groups=("offline",))
def offline_mod_fixture(case: TestCase) -> None:
    client = case.client("default")
    with case.step("stage local mod fixture"):
        client.write_game_file(
            "mods/amp-offline-fixture.jar",
            valid_mod_jar_bytes({"modId": "amp_offline_fx", "version": "1.0.0", "marker": "offline"}, minecraft_version=case.target.minecraft),
        )

    with case.step("boot client and verify bridge ready"):
        client.start(fast_timers=case.fast_timers)
        bridge = client.wait_ready(timeout=float(case.settings["timeouts"]["clientStartSeconds"]))
        assert bridge.state().get("screenName") == "TitleScreen"

    with case.step("quit cleanly"):
        client.stop(force=False)


HOSTING_UI_FILE = "automodpack/host-modpack/main/config/hosting-ui.txt"


HOST_JOURNAL = "automodpack/server/journal.jsonl"


def host_content_token(game_dir: Path) -> str:
    """The content token of the newest generation hosted from `game_dir`; the screen draws its outcome line outside any widget."""
    journal = game_dir / HOST_JOURNAL
    lines = journal.read_text(encoding="utf-8").splitlines() if journal.is_file() else []
    return str(json.loads(lines[-1]).get("contentToken") or "") if lines else ""


def _click_first(bridge, labels: tuple[str, ...], *, timeout: float = 30.0) -> str:
    """Clicks the first button whose label is present; menus rename these across Minecraft versions."""
    found = bridge.wait_until(
        lambda g: next((label for label in labels if select_elements(g, Selector(role="button", text=label, enabled=True))), None),
        timeout=timeout,
        desc=f"one of {labels}",
    )
    bridge.click(Selector(role="button", text=found, enabled=True))
    return found


def run_command(bridge, command: str) -> None:
    """Runs a chat command the way a player does; the screen it may open can replace the chat at once."""
    bridge.open_chat(command)
    chat = bridge.wait_until(lambda s: s.get("screenName"), timeout=15.0, use_gui=False, desc="open chat screen")
    bridge.key(257)
    bridge.wait_until(lambda s: s.get("screenName") != chat, timeout=15.0, use_gui=False, desc=f"submit {command}")


def open_server_screen(bridge) -> None:
    run_command(bridge, "/automodpack")
    bridge.wait_screen("ServerScreen", timeout=30.0)
    bridge.wait_until(lambda g: not select_elements(g, Selector(text="Loading...")), timeout=60.0, desc="the server's state")


def publish_from_screen(bridge, game_dir: Path, *, notes: str = "", capture=lambda screen: None) -> None:
    """Publishes from the open Server screen and waits until the journal has the new version."""
    before = host_content_token(game_dir)
    bridge.click(Selector(role="button", key="automodpack.server.publishConfirm", enabled=True), timeout=60.0)
    bridge.wait_screen("ServerPublishScreen")
    confirm = Selector(role="button", key="automodpack.server.publishConfirm", enabled=True)
    bridge.wait_until(lambda g: select_elements(g, confirm) or None, timeout=120.0, desc="the preview of the next version")
    if notes:
        bridge.type_text(Selector(role="textfield"), notes)
    capture("publish")
    bridge.click(confirm)
    bridge.wait_screen("ServerScreen")
    bridge.wait_until(
        lambda g: select_elements(g, Selector(role="button", key="automodpack.server.publishConfirm", enabled=True)) and host_content_token(game_dir) not in ("", before) or None,
        timeout=180.0,
        desc="the new version is published",
    )


def wait_until_in_world(bridge, *, timeout: float = 240.0) -> None:
    deadline = time.monotonic() + timeout
    while True:
        try:
            st = bridge.state()
            if st.get("inWorld") and st.get("screenName") is None:
                return
        except (BridgeError, OSError):
            if time.monotonic() > deadline:
                raise
        if time.monotonic() > deadline:
            raise TimeoutError("the singleplayer world did not finish loading")
        time.sleep(0.5)


def create_singleplayer_world(bridge) -> None:
    bridge.click(Selector(role="button", text="Singleplayer"))
    # A fresh instance usually skips the world list and opens world creation directly; screen names are obfuscated on
    # older Fabric versions, so the list is told apart by its Play button.
    bridge.wait_until(lambda g: select_elements(g, Selector(role="button", text="Create New World")) or None, desc="world selection")
    if select_elements(bridge.gui(), Selector(role="button", text="Play Selected World")):
        bridge.click(Selector(role="button", text="Create New World"))
        bridge.wait_until(lambda g: not select_elements(g, Selector(role="button", text="Play Selected World")), desc="world creation")
    # The click starts loading the world inside its own handler, and older versions prepare spawn chunks on the
    # render thread, so the bridge may not answer the click or anything else until the world is up.
    try:
        bridge.click(Selector(role="button", text="Create New World", enabled=True), timeout=30.0)
    except (BridgeError, OSError):
        pass
    wait_until_in_world(bridge)


@scenario("hosting-ui", description="Open a singleplayer world, then the LAN screen's Modpack sharing button, and publish from the server screen, with screenshots", groups=("offline", "ui"))
def hosting_ui(case: TestCase) -> None:
    client = case.client("default")
    client.write_game_file(HOSTING_UI_FILE, b"published by the hosting-ui scenario\n")
    with case.step("boot client"):
        client.start(fast_timers=case.fast_timers, render=True)
        bridge = client.wait_ready(timeout=float(case.settings["timeouts"]["clientStartSeconds"]))
        bridge.wait_screen("TitleScreen")

    with case.step("create a singleplayer world"):
        create_singleplayer_world(bridge)

    with case.step("open the LAN screen and check the Modpack sharing button"):
        bridge.pause()
        _click_first(bridge, ("Open to LAN", "Multiplayer Options", "World Options"))
        bridge.wait_until(lambda g: select_elements(g, Selector(role="button", text="Modpack sharing")) or None, desc="Modpack sharing button")
        bridge.screenshot("lan_screen")
        bridge.assert_layout_clean()

    with case.step("open the server screen and publish a change"):
        bridge.click(Selector(role="button", text="Modpack sharing"))
        bridge.wait_screen("ServerScreen")
        bridge.wait_until(lambda g: select_elements(g, Selector(role="button", key="automodpack.server.publishConfirm", enabled=True)) or None, timeout=60.0, desc="the world's pack")
        bridge.screenshot("server_screen")
        bridge.assert_layout_clean()
        if not host_content_token(client.game_dir):
            raise AssertionError("opening the world must generate the seeded pack")
        client.write_game_file(HOSTING_UI_FILE, b"changed by the hosting-ui scenario\n")
        publish_from_screen(bridge, client.game_dir)
        bridge.screenshot("server_published")
        bridge.assert_layout_clean()

    with case.step("quit cleanly"):
        client.stop(force=False)


@scenario("world-guard-ui", description="Open a mismatched singleplayer world, verify WorldModpackWarningScreen layout, backup, and continue", groups=("offline", "ui"))
def world_guard_ui(case: TestCase) -> None:
    client = case.client("default")
    with case.step("boot client"):
        client.start(fast_timers=case.fast_timers, render=True)
        bridge = client.wait_ready(timeout=float(case.settings["timeouts"]["clientStartSeconds"]))
        bridge.wait_screen("TitleScreen")

    with case.step("create a singleplayer world and return to title"):
        create_singleplayer_world(bridge)

        bridge.pause()
        _click_first(bridge, ("Save and Quit to Title",))
        bridge.wait_screen("TitleScreen", timeout=60.0)

    with case.step("stamp world with a different modpack and reopen"):
        saves_dir = client.game_dir / "saves"
        world_dirs = [p for p in saves_dir.iterdir() if p.is_dir()]
        assert world_dirs, f"expected a created world under {saves_dir}"
        world_dir = world_dirs[0]
        stamp_path = world_dir / "automodpack-world.json"
        stamp_path.write_text(
            json.dumps({
                "schemaVersion": 1,
                "modpackId": "alpha01",
                "modpackName": "Alpha Pack",
                "contentToken": "0" * 40,
                "packSeq": 1,
                "enabledGroups": [],
                "updatedAt": "2026-12-08T00:00:00Z",
            }),
            encoding="utf-8",
        )

        bridge.click(Selector(role="button", text="Singleplayer"))
        bridge.wait_until(lambda g: select_elements(g, Selector(role="button", text="Play Selected World")) or None, desc="world list")

        def _select_first_world(g: dict):
            if select_elements(g, Selector(role="button", text="Play Selected World", enabled=True)):
                return True
            width = int(g.get("width") or 854)
            bridge.call("click", x=width // 2, y=72, button=0, screenRevision=g["screenRevision"])
            return None

        bridge.wait_until(_select_first_world, desc="Play Selected World enabled")
        bridge.click(Selector(role="button", text="Play Selected World", enabled=True))
        bridge.wait_screen("WorldModpackWarningScreen", timeout=30.0)

    with case.step("inspect warning screen layout, checkbox toggle, and backup + continue"):
        gui = bridge.gui()
        assert select_elements(gui, Selector(role="button", text="Back", enabled=True)), "Back button must be enabled"
        assert select_elements(gui, Selector(role="button", key="automodpack.worldGuard.action.backupAndContinue", enabled=True)), "Back Up & Continue must be default"
        assert select_elements(gui, Selector(role="button", key="automodpack.worldGuard.action.switchPack", enabled=False)), "Switch button must be disabled when not cached"
        bridge.screenshot("world_guard_warning")
        bridge.assert_layout_clean()

        bridge.click(Selector(text="Back up world before loading"))
        bridge.wait_until(lambda g: select_elements(g, Selector(role="button", text="Continue Anyway", enabled=True)) or None, desc="Continue Anyway after uncheck")
        bridge.screenshot("world_guard_unchecked")
        bridge.assert_layout_clean()

        bridge.click(Selector(text="Back up world before loading"))
        bridge.wait_until(lambda g: select_elements(g, Selector(role="button", key="automodpack.worldGuard.action.backupAndContinue", enabled=True)) or None, desc="Back Up & Continue after recheck")

        try:
            bridge.click(Selector(role="button", key="automodpack.worldGuard.action.backupAndContinue", enabled=True), timeout=30.0)
        except (BridgeError, OSError):
            pass
        wait_until_in_world(bridge)

        backups_dir = client.game_dir / "backups"
        zips = list(backups_dir.glob("*.zip")) if backups_dir.is_dir() else []
        assert zips, f"expected a backup zip under {backups_dir}"
        assert not stamp_path.exists(), f"expected {stamp_path} to be removed after continuing into vanilla"

    with case.step("quit cleanly"):
        client.stop(force=False)
