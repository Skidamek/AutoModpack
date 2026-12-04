"""Fast client-only offline scenarios (zero server boot)."""
from __future__ import annotations

import time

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


def _token_line(gui: dict) -> str:
    return next((line for e in (gui.get("other") or ()) for line in str(e.get("text") or "").splitlines() if line.startswith("Content token:")), "")


def _click_first(bridge, labels: tuple[str, ...], *, timeout: float = 30.0) -> str:
    """Clicks the first button whose label is present; menus rename these across Minecraft versions."""
    found = bridge.wait_until(
        lambda g: next((label for label in labels if select_elements(g, Selector(role="button", text=label, enabled=True))), None),
        timeout=timeout,
        desc=f"one of {labels}",
    )
    bridge.click(Selector(role="button", text=found, enabled=True))
    return found


@scenario("hosting-ui", description="Open a singleplayer world, then the LAN screen's Hosting button and the hosting screen, with screenshots", groups=("offline", "ui"))
def hosting_ui(case: TestCase) -> None:
    client = case.client("default")
    client.write_game_file(HOSTING_UI_FILE, b"published by the hosting-ui scenario\n")
    with case.step("boot client"):
        client.start(fast_timers=case.fast_timers, render=True)
        bridge = client.wait_ready(timeout=float(case.settings["timeouts"]["clientStartSeconds"]))
        bridge.wait_screen("TitleScreen")

    with case.step("create a singleplayer world"):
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
        deadline = time.monotonic() + 240.0
        while True:
            try:
                st = bridge.state()
                if st.get("inWorld") and st.get("screenName") is None:
                    break
            except (BridgeError, OSError):
                if time.monotonic() > deadline:
                    raise
            if time.monotonic() > deadline:
                raise TimeoutError("the singleplayer world did not finish loading")
            time.sleep(0.5)

    with case.step("open the LAN screen and check the Hosting button"):
        bridge.pause()
        _click_first(bridge, ("Open to LAN", "Multiplayer Options", "World Options"))
        bridge.wait_until(lambda g: select_elements(g, Selector(role="button", text="Hosting")) or None, desc="Hosting button")
        bridge.screenshot("lan_screen")
        bridge.assert_layout_clean()

    with case.step("open the hosting screen and generate"):
        bridge.click(Selector(role="button", text="Hosting"))
        bridge.wait_screen("HostingScreen")
        bridge.wait_until(lambda g: select_elements(g, Selector(role="button", text="Generate", enabled=True)) or None, timeout=60.0, desc="hosting overview loaded")
        bridge.screenshot("hosting_screen")
        bridge.assert_layout_clean()
        before = _token_line(bridge.gui())
        if not before:
            raise AssertionError("opening the world must generate the seeded pack")
        client.write_game_file(HOSTING_UI_FILE, b"changed by the hosting-ui scenario\n")
        bridge.click(Selector(role="button", text="Generate", enabled=True))
        bridge.wait_until(
            lambda g: g if select_elements(g, Selector(role="button", text="Generate", enabled=True)) and _token_line(g) not in ("", before) else None,
            timeout=180.0,
            desc="Generate in a running world publishes a new content token",
        )
        bridge.screenshot("hosting_generated")
        bridge.assert_layout_clean()

    with case.step("quit cleanly"):
        client.stop(force=False)
