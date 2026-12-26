"""Release-gate scenarios ported from legacy YAMLs: pinned connect, packless server, restart deletion, and real 10s countdown."""
from __future__ import annotations

import re
import time

from ..bridge import Selector, select_elements
from ..harness import TestCase
from ..mods import resolve_mod
from . import (
    accept_certificate_and_confirm,
    rcon_generate,
    scenario,
    wait_for_client_file,
    wait_for_tls_fingerprint,
    wait_for_update_journal_settled,
)


@scenario(
    "pinned-direct-connect",
    description="Join via host#amp1=<fp> (no TOFU prompt), then verify plain reconnect still prompts (no trust imported)",
    groups=("release",),
)
def pinned_direct_connect(case: TestCase) -> None:
    marker_rel = "config/amp-pinned-marker.txt"
    marker_val = "pinned-ok\n"

    with case.step("stage and boot server + client"):
        case.configure_server(connection_mode="HOLEPUNCH")
        case.stage_server_file(marker_rel, marker_val)
        client = case.client("default")
        case.server.start()
        client.start(fast_timers=case.fast_timers)
        case.server.wait_ready(timeout=float(case.settings["timeouts"]["serverStartSeconds"]))
        fp = wait_for_tls_fingerprint(case)
        bridge = client.wait_ready(timeout=float(case.settings["timeouts"]["clientStartSeconds"]))

    with case.step("connect with #amp1= pin and verify it skips FingerprintVerificationScreen"):
        bridge.connect(f"{case.server.host}:{case.server.game_port}#amp1={fp}")
        bridge.wait_screen("PackConfirmScreen", timeout=60.0)
        accept_certificate_and_confirm(case, bridge, check_layout=True)
        wait_for_client_file(client, marker_rel, expected_text=marker_val, timeout=120.0)

    with case.step("relaunch and verify plain address still requires manual fingerprint verification"):
        client.stop(force=False)
        client.start(fast_timers=case.fast_timers)
        bridge = client.wait_ready(timeout=float(case.settings["timeouts"]["clientStartSeconds"]))
        bridge.connect(f"{case.server.host}:{case.server.game_port}")
        bridge.wait_screen("FingerprintVerificationScreen", timeout=60.0)
        accept_certificate_and_confirm(case, bridge, check_layout=True)
        bridge.wait_in_world(timeout=60.0)
        client.stop(force=False)


@scenario(
    "no-modpack-server",
    description="Server with all files excluded publishes nothing and allows vanilla modded join",
    groups=("release",),
)
def no_modpack_server(case: TestCase) -> None:
    with case.step("configure server with empty pack rules"):
        case.configure_server(
            connection_mode="HOLEPUNCH",
            overrides={
                "groups": {
                    "main": {
                        "selection": "REQUIRED",
                        "from-server": ["config/excluded-only.txt"],
                        "exclude": ["config/excluded-only.txt"],
                    }
                }
            },
        )
        case.stage_server_file("config/excluded-only.txt", "excluded\n")

    client = case.client("default")
    with case.step("boot server and client in parallel"):
        case.server.start()
        client.start(fast_timers=case.fast_timers)
        case.server.wait_ready(timeout=float(case.settings["timeouts"]["serverStartSeconds"]))
        case.server.wait_for_log(r"Nothing to sync", timeout=30.0)
        bridge = client.wait_ready(timeout=float(case.settings["timeouts"]["clientStartSeconds"]))

    with case.step("join packless server directly into world"):
        bridge.connect(f"{case.server.host}:{case.server.game_port}")
        bridge.wait_in_world(timeout=60.0)
        assert client.read_game_file("config/excluded-only.txt") is None
        client.stop(force=False)


@scenario(
    "restart-deletion",
    description="Publish v2 removing a synced file and mod jar; verify both stay gone after restart",
    groups=("release",),
)
def restart_deletion(case: TestCase) -> None:
    keep_rel = "config/amp-keep.txt"
    doomed_rel = "config/amp-doomed.txt"
    doomed_mod = "automodpack/client/active/mods/amp-doomed-mod.jar"

    with case.step("stage v1 with keep + doomed files and mod jar"):
        case.configure_server(connection_mode="HOLEPUNCH")
        case.stage_server_file(keep_rel, "keep-v1\n")
        case.stage_server_file(doomed_rel, "doomed-v1\n")
        case.stage_server_mod("amp-doomed-mod.jar", {"modId": "amp_doomed_mod", "version": "1.0.0", "marker": "v1"})

    client = case.client("default")
    with case.step("boot and sync v1"):
        case.server.start()
        client.start(fast_timers=case.fast_timers)
        case.server.wait_ready(timeout=float(case.settings["timeouts"]["serverStartSeconds"]))
        bridge = client.wait_ready(timeout=float(case.settings["timeouts"]["clientStartSeconds"]))
        bridge.connect(f"{case.server.host}:{case.server.game_port}")
        accept_certificate_and_confirm(case, bridge, check_layout=True)
        wait_for_client_file(client, keep_rel, expected_text="keep-v1\n", timeout=120.0)
        wait_for_client_file(client, doomed_rel, expected_text="doomed-v1\n", timeout=30.0)
        wait_for_update_journal_settled(client)
        assert client.game_file_exists(doomed_mod), "v1 did not install the mod jar this scenario removes"

    with case.step("publish v2 removing doomed file and mod jar"):
        case.stage_server_file(keep_rel, "keep-v2\n")
        (case.server.server_dir / doomed_rel).unlink(missing_ok=True)
        (case.server.server_dir / "mods" / "amp-doomed-mod.jar").unlink(missing_ok=True)
        rcon_generate(case)

    with case.step("relaunch, apply v2, restart again, and verify doomed file stays gone"):
        client.stop(force=False)
        client.start(fast_timers=case.fast_timers)
        bridge = client.wait_ready(timeout=float(case.settings["timeouts"]["clientStartSeconds"]))
        bridge.connect(f"{case.server.host}:{case.server.game_port}")
        accept_certificate_and_confirm(case, bridge, check_layout=True)
        wait_for_client_file(client, keep_rel, expected_text="keep-v2\n", timeout=120.0)
        client.stop(force=False)
        client.start(fast_timers=case.fast_timers)
        bridge = client.wait_ready(timeout=float(case.settings["timeouts"]["clientStartSeconds"]))
        keep = client.read_game_file(keep_rel)
        assert keep == "keep-v2\n", f"{keep_rel} is {keep!r} after restart, expected v2"
        assert client.read_game_file(doomed_rel) is None, "Removed file reappeared after restart"
        assert not client.game_file_exists(doomed_mod), "Removed mod jar reappeared after restart"
        client.stop(force=False)


@scenario(
    "unverified-countdown",
    description="Verify the real 10-second unverified-pack safety countdown locks and then unlocks the ack checkbox",
    groups=("release",),
)
def unverified_countdown(case: TestCase) -> None:
    with case.step("stage server with unverified mod jar"):
        case.configure_server(connection_mode="HOLEPUNCH")
        case.stage_server_mod("amp-countdown-mod.jar", {"modId": "amp_countdown_mod", "version": "1.0.0", "marker": "lock"})

    render = case.provider.capabilities.rendered_ui
    client = case.client("default")
    with case.step("boot server and client with real timers (fastTimers=false)"):
        case.server.start()
        client.start(fast_timers=False, render=render)
        case.server.wait_ready(timeout=float(case.settings["timeouts"]["serverStartSeconds"]))
        fp = wait_for_tls_fingerprint(case)
        bridge = client.wait_ready(timeout=float(case.settings["timeouts"]["clientStartSeconds"]))

    with case.step("verify install button starts locked and unlocks after countdown"):
        bridge.connect(f"{case.server.host}:{case.server.game_port}#amp1={fp}")
        bridge.wait_screen("PackConfirmScreen", timeout=60.0)
        bridge.assert_layout_clean()
        if case.provider.capabilities.rendered_ui:
            time.sleep(0.25)
            bridge.screenshot("pack_confirm_unverified")
        t0 = time.monotonic()
        g = bridge.gui()
        install_btns = [
            b for b in (g.get("buttons") or ())
            if "automodpack.firstConnect.download" in ({b.get("key")} | set(b.get("keys") or ()))
            or str(b.get("text", "")).lower().startswith("install")
        ]
        assert install_btns, f"Expected Install button on PackConfirmScreen; buttons={g.get('buttons')}"
        assert install_btns[0].get("enabled") is False, "Install button must start locked while countdown runs"
        bridge.wait_until(
            lambda s: any(
                ("automodpack.firstConnect.download" in ({b.get("key")} | set(b.get("keys") or ()))
                 or str(b.get("text", "")).lower().startswith("install"))
                and b.get("enabled")
                for b in (s.get("buttons") or ())
            ),
            timeout=20.0,
            desc="install button unlock after countdown",
        )
        elapsed = time.monotonic() - t0
        assert elapsed >= 7.0, f"Countdown unlocked too quickly ({elapsed:.1f}s)"
        client.stop(force=False)


_RC7 = {
    "url": "https://cdn.modrinth.com/data/k68glP2e/versions/s49Ma0rZ/automodpack-5.0.0-rc.7.jar",
    "sha512": "29aeedfac5b4dec1f62d4ccba574c34aaccbe0f5b7be81c4a046c8c59b77eff9207c99d4dda372df753bb19fe1bc5479d8cc9186f6737b83c97cae92445f9ff1",
}
# rc.7 names the key require-modpack in its server.conf.
_REQUIRE = re.compile(r'(require-modpack"?\s*[:=]\s*)(true|false)')


def _set_require(case: TestCase, value: bool) -> None:
    conf = case.server.server_dir / "automodpack" / "server.conf"
    assert conf.is_file(), f"rc.7 did not write {conf}"
    text, count = _REQUIRE.subn(lambda m: m.group(1) + ("true" if value else "false"), conf.read_text(encoding="utf-8"))
    assert count == 1, f"expected exactly one require-modpack key in {conf}, found {count}"
    conf.write_text(text, encoding="utf-8")


@scenario(
    "legacy-optional-server",
    description="A current client joins an optional rc.7 server without syncing anything, and a required rc.7 server still refuses it",
    groups=("release",),
    targets=("1.21.1-fabric", "1.20.1-forge"),
)
def legacy_optional_server(case: TestCase) -> None:
    case.use_server_artifact(resolve_mod(_RC7))
    timeouts = case.settings["timeouts"]

    with case.step("generate the rc.7 config and make the pack optional"):
        case.stage_server_mod("amp-legacy-mod.jar", {"modId": "amp_legacy_mod", "version": "1.0.0", "marker": "legacy"})
        case.server.start()
        case.server.wait_ready(timeout=float(timeouts["serverStartSeconds"]))
        case.server.stop(force=False)
        _set_require(case, False)

    client = case.client("default")
    with case.step("join the optional rc.7 server without syncing"):
        case.server.start()
        client.start(fast_timers=case.fast_timers)
        case.server.wait_ready(timeout=float(timeouts["serverStartSeconds"]))
        bridge = client.wait_ready(timeout=float(timeouts["clientStartSeconds"]))
        bridge.connect(f"{case.server.host}:{case.server.game_port}")
        bridge.wait_in_world(timeout=90.0)
        case.server.wait_for_log(r"has not installed AutoModpack", timeout=30.0)
        assert "answering like a client without AutoModpack" in client.game_log(), "client did not decline the legacy handshake"
        assert not list(client.game_dir.rglob("amp-legacy-mod*.jar")), "a pack file reached the client across a contract mismatch"
        client.stop(force=False)

    with case.step("a required rc.7 server still refuses"):
        case.server.stop(force=False)
        _set_require(case, True)
        case.server.start()
        case.server.wait_ready(timeout=float(timeouts["serverStartSeconds"]))
        client.start(fast_timers=case.fast_timers)
        bridge = client.wait_ready(timeout=float(timeouts["clientStartSeconds"]))
        bridge.connect(f"{case.server.host}:{case.server.game_port}")
        bridge.wait_screen("DisconnectedScreen", timeout=60.0)
        assert not list(client.game_dir.rglob("amp-legacy-mod*.jar")), "a pack file reached the client across a contract mismatch"
        client.stop(force=False)


_FUTURE_SERVER = ["-Dautomodpack.autotest.wireContract=999", "-Dautomodpack.autotest.amVersion=99.0.0"]


@scenario(
    "future-contract-server",
    description="An optional server on a newer wire contract shows the short version offer (Join without, Back), and a required one refuses",
    groups=("release", "ui"),
)
def future_contract_server(case: TestCase) -> None:
    timeouts = case.settings["timeouts"]
    case.configure_server(overrides={"require-automodpack": False})
    case.stage_server_mod("amp-future-mod.jar", {"modId": "amp_future_mod", "version": "1.0.0", "marker": "future"})
    render = case.provider.capabilities.rendered_ui
    client = case.client("default")

    def connect(*, first_contact: bool) -> None:
        bridge.connect(f"{case.server.host}:{case.server.game_port}")
        if not first_contact:
            return
        bridge.wait_screen("FingerprintVerificationScreen", timeout=60.0)
        bridge.type_text(Selector(role="textfield"), wait_for_tls_fingerprint(case), timeout=10.0)
        bridge.click(Selector(role="button", key="automodpack.validation.verify", enabled=True), timeout=10.0)

    def open_offer(*, first_contact: bool = False) -> object:
        connect(first_contact=first_contact)
        bridge.wait_screen("MessageScreen", timeout=60.0)
        bridge.wait_until(lambda g: select_elements(g, Selector(role="button", key="automodpack.offer.joinWithout")), timeout=15.0, desc="short version offer")
        return bridge.gui()

    with case.step("an optional future server shows the short offer without an update button"):
        case.server.start(extra_jvm_args=_FUTURE_SERVER)
        client.start(fast_timers=case.fast_timers, render=render)
        case.server.wait_ready(timeout=float(timeouts["serverStartSeconds"]))
        bridge = client.wait_ready(timeout=float(timeouts["clientStartSeconds"]))
        gui = open_offer(first_contact=True)
        assert not select_elements(gui, Selector(role="button", key="automodpack.versionOffer.updateButton")), "no AutoModpack 99.0.0 exists, so Update must not show"
        assert "Action: SHORT_OFFER" in client.game_log(), "client did not take the short-offer cell"
        bridge.assert_layout_clean()
        if render:
            time.sleep(0.25)
            bridge.screenshot("version_offer")

    with case.step("Back returns to the server list"):
        bridge.click(Selector(role="button", key="automodpack.back", enabled=True), timeout=15.0)
        bridge.wait_screen("JoinMultiplayerScreen", timeout=30.0)

    with case.step("Join without enters the world with nothing synced"):
        open_offer()
        bridge.click(Selector(role="button", key="automodpack.offer.joinWithout", enabled=True), timeout=15.0)
        bridge.wait_in_world(timeout=90.0)
        assert not list(client.game_dir.rglob("amp-future-mod*.jar")), "a pack file reached the client across a contract mismatch"
        client.stop(force=False)

    with case.step("a required future server refuses, on first contact and once trusted"):
        case.server.stop(force=False)
        case.configure_server(overrides={"require-automodpack": True})
        case.server.start(extra_jvm_args=_FUTURE_SERVER)
        client = case.client("newcomer")
        client.start(fast_timers=case.fast_timers)
        case.server.wait_ready(timeout=float(timeouts["serverStartSeconds"]))
        bridge = client.wait_ready(timeout=float(timeouts["clientStartSeconds"]))
        for first_contact in (True, False):
            connect(first_contact=first_contact)
            bridge.wait_screen("DisconnectedScreen", timeout=60.0)
            bridge.click(Selector(role="button", key="gui.toMenu", enabled=True), timeout=15.0)
            bridge.wait_screen("TitleScreen", timeout=30.0)
        assert "Action: SYNC_VERSION_OR_REFUSE" in client.game_log(), "client did not take the required-mismatch cell"
        assert not list(client.game_dir.rglob("amp-future-mod*.jar")), "a pack file reached the client across a contract mismatch"
        client.stop(force=False)
