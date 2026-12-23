"""Hotwire live loading: a modpack change made from the manager loads into the running game."""
from __future__ import annotations

import json
import os
import re
import shutil
import subprocess
import time
import zipfile
from pathlib import Path

from ..bridge import Selector, select_elements
from ..config import REPO_ROOT
from ..harness import TestCase
from ..hmc import offline_identity
from ..mods import resolve_mod
from . import (
    accept_certificate_and_confirm,
    scenario,
    wait_for_client_file,
    wait_for_tls_fingerprint,
)
from .atlas import _open_timeline, _restore_and_watch, _timeline_events

# Hotwire hard-depends on Fabric API.
_CDN = "https://cdn.modrinth.com/data/P7dR8mSH/versions/"
_FABRIC_API = {
    "url": {
        "1.21.1-fabric": _CDN + "xAFIszFy/fabric-api-0.116.19%2B1.21.1.jar",
        "1.21.4-fabric": _CDN + "p96k10UR/fabric-api-0.119.4%2B1.21.4.jar",
        "1.21.5-fabric": _CDN + "kKEGlsne/fabric-api-0.128.2%2B1.21.5.jar",
        "1.21.8-fabric": _CDN + "g58ofrov/fabric-api-0.136.1%2B1.21.8.jar",
        "1.21.10-fabric": _CDN + "tV4Gc0Zo/fabric-api-0.138.4%2B1.21.10.jar",
        "1.21.11-fabric": _CDN + "aBAd8A8F/fabric-api-0.141.7%2B1.21.11.jar",
        "26.1-fabric": _CDN + "1Tj1Vv5F/fabric-api-0.155.4%2B26.1.2.jar",
        "26.2-fabric": _CDN + "cSTVVyPF/fabric-api-0.161.1%2B26.2.jar",
        "26.3-fabric": _CDN + "nhe4QKNC/fabric-api-0.169.0%2B26.3.jar",
        "26.4-fabric": _CDN + "QTMtwM7B/fabric-api-0.169.3%2B26.4.jar",
    },
    "sha512": {
        "1.21.1-fabric": "f63299c1af20f56938b34cfdd800dceb867906cd02c4c9ff05181c5f2bf4b4511febe4e0ff47541ed22684db560974b4de93952c11cc5ea77165a7c614f26b82",
        "1.21.4-fabric": "16b679f6a42549ca3b6bc147de710b2c8ba2d5e4661ed88df22782c05a4a5f6c1163d7b13867687ed91acde0fdfe5a5037d05662431c946865b58396284e7ee7",
        "1.21.5-fabric": "0e42b72d1a63a45c1b64cdabafd15f4d236bbda5521964d687afa1f833d4022f96c7ffab5dd4471aba0190be588f092d156bf14a50b794895fb3286ec899bcf7",
        "1.21.8-fabric": "eb1a6b5fc9912c68409493f10f43c3b61adda1d789ede9c83b16d0a95a2eb96bd630472866e163960479eb1b4d1196d09ade5aadc9da62624e800640c706c4a9",
        "1.21.10-fabric": "5e64c53391dfd1c059777d671c52be17a4e27a29d9bd7340ea9e3f55ce7a770b38db0a15e0966e981ee8c1b9372fb89543a278521624689268acebb85bd5c6e9",
        "1.21.11-fabric": "23758d496268e905b228311dd61fe1c5409323f5ae703d618bce47f50553d1bd882aec218a831079ebf98702646a5f1e12a2c50746a6a1e04c0ddccd8f267487",
        "26.1-fabric": "db6bf7e28e8f1fb26bcd17408f82f747f61556b77a4b2635aa67fb22815523dba1bdfd1e05d8be126c154a4dc3e9988ab56adbdf06481a7d3168289981e3c60b",
        "26.2-fabric": "621b358bee5b9ffd09d70f8a540d78a2383bd3accff0345b1adb9596ea6364fd55aa420ee7624375b2904423e0bcca71c7e5f5776c29fcc1bf8a7a0495b55444",
        "26.3-fabric": "de3cf06d71059aeaf57f8e24ef32ca32316ef0d97b499998797807c30d87509868dad221d752658d50f0a4940342cd4dbe11ded3aa7a04b8c9c3c2c2c86b6772",
        "26.4-fabric": "4c9ff353ab454881448714bbbeceff68578822fb18455b6f2cd980ab43b3398b00a4bae06957c7f9bdc9ae3b800f27968530100f810eb194cb45cb32245b2f55",
    },
}


_RELEASED = "https://cdn.modrinth.com/data/6CCeZxnF/versions/"
_OLD_MC = ("1.21.1", "1.21.4", "1.21.5", "1.21.8", "1.21.10", "1.21.11")
_NEW_MC = ("26.1", "26.2", "26.3", "26.4")
_HOTWIRE = {
    "url": {
        **{f"{mc}-fabric": _RELEASED + "P7xM1Jsi/hotwire-0.9.8.2-beta.6%2Bmc1.21.1-1.21.11.jar" for mc in _OLD_MC},
        **{f"{mc}-fabric": _RELEASED + "blUc1hlh/hotwire-0.9.8.2-beta.6%2Bmc26.1-26.4.jar" for mc in _NEW_MC},
    },
    "sha512": {
        **{f"{mc}-fabric": "a560ed7288f98227080294807a1c919cef9080f400cee8352f25a7aa688e6051257887ce9c3ed16f309a528e6c50d7ef5a0a37b6453cb0aa121c95c18e776c11"
           for mc in _OLD_MC},
        **{f"{mc}-fabric": "ec30983adaeabc461b7a8ead1eab6e64a95212bdd0fe14dcca8b736db6318c82d7c240b871d4b1533356aab78a9c0bd7e34c3c4b55ef79f6b758cf122c33767e"
           for mc in _NEW_MC},
    },
}

# Hotwire 0.9.7.6 (API revision 4) is too old for live loading.
_OLD_HOTWIRE = {
    "url": {
        **{f"{mc}-fabric": _RELEASED + "LWNPRtTr/hotwire-0.9.7.6-beta.3%2Bmc1.21.1-1.21.11.jar" for mc in _OLD_MC},
        **{f"{mc}-fabric": _RELEASED + "a9dFiejU/hotwire-0.9.7.6-beta.3%2Bmc26.1-26.4.jar" for mc in _NEW_MC},
    },
    "sha512": {
        **{f"{mc}-fabric": "0e556a5f2c97db6d8e1afc021cf3c32e2600f30afac9fb30e013445612838e0e0e9fe889577d0f5c05310ede89de9a8d2a4bd59d05a8859ef398254aa3741f3a"
           for mc in _OLD_MC},
        **{f"{mc}-fabric": "835a12d243e29205aa3f7f02318bd66368ef9a6c62fb2f26090754d7d5a3219f0a3ae77b3f8b743ecedc1efd0d633a5d3d509df4202bf4cd7d2170f48d103017"
           for mc in _NEW_MC},
    },
}


def _rows(gui: dict) -> str:
    return " ".join(str(e.get("text") or "") for e in gui.get("other") or ())


def _hotwire_jar(case: TestCase) -> Path:
    return resolve_mod(_HOTWIRE, target_id=case.target.id)


def _major_version(jar: Path) -> str:
    with zipfile.ZipFile(jar) as archive:
        version = json.loads(archive.read("fabric.mod.json"))["version"]
    return str(version).replace("+", ".").replace("-", ".").split(".", 1)[0]


def _has_key(gui: dict, key: str) -> bool:
    english = json.loads((REPO_ROOT / "src/main/resources/assets/automodpack/lang/en_us.json").read_text(encoding="utf-8"))
    pattern = ".+?".join(re.escape(part) for part in english[key].split("%s"))
    shown = " ".join(str(e.get("text") or "") for e in gui.get("other") or ())
    return bool(select_elements(gui, Selector(key=key))) or re.search(pattern, shown) is not None


def _boot(case: TestCase, client, jvm_args: list[str], *, render: bool = False):
    for attempt in range(3):
        client.start(fast_timers=case.fast_timers, render=render, extra_jvm_args=jvm_args)
        try:
            return client.wait_ready(timeout=float(case.settings["timeouts"]["clientStartSeconds"]))
        except RuntimeError as error:
            if "exited early" not in str(error) or attempt == 2:
                raise
    raise AssertionError("unreachable")


def _back_to_manager(bridge) -> None:
    if bridge.state().get("screenName") == "TitleScreen":
        bridge.click(Selector(role="button", key="menu.multiplayer", enabled=True), timeout=15.0)
        bridge.wait_screen("JoinMultiplayerScreen", timeout=30.0)
    bridge.click(Selector(role="button", key="automodpack.packManager.button", enabled=True), timeout=15.0)
    bridge.wait_screen("InstalledModpacksScreen", timeout=30.0)


def _open_settings(bridge) -> None:
    name = bridge.state().get("screenName")
    if name == "ModpackSettingsScreen":
        return
    if name != "InstalledModpacksScreen":
        _back_to_manager(bridge)
    bridge.click(Selector(role="other", text="Live Pack"), timeout=15.0)
    bridge.wait_screen("ModpackSettingsScreen", timeout=30.0)


def _publish(case: TestCase) -> None:
    assert case.server.rcon("automodpack generate").returncode == 0
    case.server.wait_for_log(r"\[Rcon: (PUBLISHED|NO_CHANGES|FAILED)", timeout=120.0)


def _has_hotwire_text(gui: dict) -> bool:
    return "hotwire" in _rows(gui).lower() or "automodpack.hotwire" in str(gui).lower()


def _accept_update(case: TestCase, bridge, fp: str, *, timeout: float = 180.0,
                   expect_hotwire_prompt: bool | None = None) -> None:
    deadline = time.monotonic() + timeout
    prompt_seen = False
    while time.monotonic() < deadline:
        st = bridge.state()
        name = st.get("screenName") or ""
        if st.get("inWorld") or name in ("Restart", "JoinMultiplayerScreen", "TitleScreen"):
            break
        gui = bridge.gui()
        hotwire_accept = [b for b in (gui.get("buttons") or ()) if str(b.get("text") or "").lower().startswith("i understand")]
        if hotwire_accept:
            prompt_seen = True
            if any(b.get("enabled") for b in hotwire_accept):
                try:
                    bridge.click(Selector(role="button", text="I understand", enabled=True), timeout=2.0)
                except TimeoutError:
                    pass  # The prompt redrew under the click; the next pass looks again.
            time.sleep(0.1)
            continue
        if name == "FingerprintVerificationScreen":
            bridge.type_text(Selector(role="textfield"), fp, timeout=10.0)
            bridge.click(Selector(role="button", key="automodpack.validation.verify", enabled=True), timeout=10.0)
            bridge.wait_until(lambda s: s.get("screenName") != "FingerprintVerificationScreen", timeout=20.0, use_gui=False, desc="leave FingerprintVerificationScreen")
            continue
        if name == "UpdatePreviewScreen":
            for label in ("continue", "update", "apply"):
                g = bridge.gui()
                if any(label in str(b.get("text", "")).lower() and b.get("enabled") for b in (g.get("buttons") or ())):
                    bridge.click(Selector(role="button", text=label, enabled=True), timeout=10.0)
                    break
            time.sleep(0.1)
            continue
        if name == "PackConfirmScreen":
            for key in ("automodpack.firstConnect.download", "automodpack.update.apply", "automodpack.confirm"):
                g = bridge.gui()
                if any(key in ({b.get("key")} | set(b.get("keys") or ())) for b in (g.get("buttons") or ())):
                    bridge.click(Selector(role="button", key=key, enabled=True), timeout=20.0)
                    break
            else:
                for label in ("download", "update", "apply", "continue"):
                    g = bridge.gui()
                    if any(label in str(b.get("text", "")).lower() for b in (g.get("buttons") or ())):
                        bridge.click(Selector(role="button", text=label, enabled=True), timeout=20.0)
                        break
            time.sleep(0.1)
            continue
        time.sleep(0.05)
    else:
        raise TimeoutError(f"Update did not reach its result within {timeout}s; last screen={bridge.state().get('screenName')!r}")
    if expect_hotwire_prompt is True:
        assert prompt_seen, "Hotwire's opening prompt did not appear in AutoModpack's screen"
    elif expect_hotwire_prompt is False:
        assert not prompt_seen, "Hotwire's opening prompt appeared unexpectedly"


def _run_from_settings(case: TestCase, bridge, action_key: str, fp: str, *, confirm_key: str | None = None,
                       expect_hotwire_prompt: bool | None = None) -> None:
    _open_settings(bridge)
    bridge.click(Selector(role="button", key=action_key, enabled=True), timeout=15.0)
    bridge.wait_until(lambda s: s.get("screenName") != "ModpackSettingsScreen", timeout=60.0, use_gui=False, desc="leave the settings")
    if confirm_key:
        bridge.wait_screen("UpdatePreviewScreen", timeout=60.0)
        bridge.click(Selector(role="button", key=confirm_key, enabled=True), timeout=15.0)
    _accept_update(case, bridge, fp, expect_hotwire_prompt=expect_hotwire_prompt)


def _expect_live(bridge, client, shot: str | None = None) -> None:
    name = bridge.state().get("screenName")
    if name == "Restart":
        gui = bridge.gui()
        loaded = _has_key(gui, "automodpack.restart.hotwireLoaded")
        partial = _has_key(gui, "automodpack.restart.hotwireLoadedPartial")
        assert loaded or partial, f"Not a Hotwire summary screen: {gui}"
        if loaded:
            assert not _has_key(gui, "automodpack.restart.description"), f"Full live load still asks for a restart: {_rows(gui)}"
        else:
            assert _has_key(gui, "automodpack.restart.description"), f"Partial live load hides the restart reason: {_rows(gui)}"
        bridge.assert_layout_clean()
        if shot:
            time.sleep(0.25)
            bridge.screenshot(shot)
        bridge.click(Selector(role="button", key="automodpack.restart.cancel", enabled=True), timeout=15.0)
        bridge.wait_until(lambda s: s.get("screenName") != "Restart", timeout=30.0, use_gui=False, desc="leave the update summary")
    else:
        assert name in ("JoinMultiplayerScreen", "TitleScreen"), f"Unexpected update end screen {name!r}"
        if shot:
            time.sleep(0.25)
            bridge.screenshot(shot)


_MARKER = "config/amp-hotwire-marker.txt"


def _install(case: TestCase, *, accepted: bool) -> tuple[object, list[str], str, Path]:
    hotwire = _hotwire_jar(case)
    client = case.client("default")
    hotwire_args = [f"-Dhotwire.cacheFolder={(client.client_root / 'hotwire-cache').as_posix()}"]

    with case.step(f"stage v1 with a pack mod and give the client Hotwire, its opening prompt {'accepted' if accepted else 'not yet accepted'}"):
        case.configure_server(connection_mode="HOLEPUNCH", overrides={"modpack": {"name": "Live Pack"}})
        case.stage_server_file(_MARKER, "v1\n")
        v1_jar = case.stage_server_mod("amp-live-1.0.0.jar", {"modId": "amp_live", "version": "1.0.0", "marker": "v1"})
        client.write_game_file(f"mods/{hotwire.name}", hotwire.read_bytes())
        fabric_api = resolve_mod(_FABRIC_API, target_id=case.target.id)
        client.write_game_file(f"mods/{fabric_api.name}", fabric_api.read_bytes())
        case.stage_server_file(f"mods/{fabric_api.name}", fabric_api.read_bytes())
        settings = {"sessionsUnused": 0, **({"promptAcceptedFor": _major_version(hotwire)} if accepted else {})}
        client.write_game_file("config/hotwire/settings.json", json.dumps(settings).encode("utf-8"))

    with case.step("install v1 by joining, which still asks for the restart"):
        case.server.start()
        client.start(fast_timers=case.fast_timers, extra_jvm_args=hotwire_args)
        case.server.wait_ready(timeout=float(case.settings["timeouts"]["serverStartSeconds"]))
        fp = wait_for_tls_fingerprint(case, timeout=60.0)
        bridge = client.wait_ready(timeout=float(case.settings["timeouts"]["clientStartSeconds"]))
        bridge.connect(f"{case.server.host}:{case.server.game_port}#amp1={fp}")
        bridge.wait_screen("PackConfirmScreen", timeout=60.0)
        keep = Selector(text="you added")
        bridge.wait_until(lambda g: any(not e.get("checked") for e in select_elements(g, keep)), timeout=10.0, desc="keep my mods unchecked by default")
        accept_certificate_and_confirm(case, bridge, check_layout=False, fingerprint=fp)
        if not accepted:
            understand = lambda g: any("i understand" in str(b.get("text") or "").lower()
                                       for b in (g.get("buttons") or ()))
            bridge.wait_until(understand, timeout=60.0, desc="Hotwire's opening prompt during first install")
            bridge.click(Selector(role="button", key="automodpack.cancel", enabled=True), timeout=15.0)
            bridge.wait_until(lambda g: not understand(g), timeout=20.0, desc="decline Hotwire's opening prompt")
        wait_for_client_file(client, _MARKER, expected_text="v1\n", timeout=120.0)
        client.stop(force=False)
    return client, hotwire_args, fp, v1_jar


def _expect_restart(bridge, shot: str | None = None) -> None:
    assert bridge.state().get("screenName") == "Restart", f"Expected the restart prompt, got {bridge.state().get('screenName')!r}"
    gui = bridge.gui()
    assert not _has_hotwire_text(gui), f"Restart prompt mentions Hotwire: {_rows(gui)}"
    assert _has_key(gui, "automodpack.restart.description"), f"Not the standard AutoModpack restart prompt: {gui}"
    bridge.assert_layout_clean()
    if shot:
        time.sleep(0.25)
        bridge.screenshot(shot)
    bridge.click(Selector(role="button", key="automodpack.restart.cancel", enabled=True), timeout=15.0)
    bridge.wait_until(lambda s: s.get("screenName") != "Restart", timeout=30.0, use_gui=False, desc="back to the game")


def _expect_blocked(bridge, says: str | tuple[str, ...], shot: str | None) -> None:
    assert bridge.state().get("screenName") == "Restart", f"Expected the restart prompt, got {bridge.state().get('screenName')!r}"
    gui = bridge.gui()
    assert _has_key(gui, "automodpack.restart.description"), f"Not the standard AutoModpack restart prompt: {gui}"
    rows = " ".join(_rows(gui).split())
    for expected in (says,) if isinstance(says, str) else says:
        needle = " ".join(expected.split())
        assert needle in rows, f"Restart prompt does not say {expected!r}: {rows!r}"
    assert _has_key(gui, "automodpack.restart.hotwireBlocked"), f"Restart prompt does not name Hotwire's refusal: {rows!r}"
    bridge.assert_layout_clean()
    if shot:
        time.sleep(0.25)
        bridge.screenshot(shot)
    bridge.click(Selector(role="button", key="automodpack.restart.cancel", enabled=True), timeout=15.0)
    bridge.wait_until(lambda s: s.get("screenName") != "Restart", timeout=30.0, use_gui=False, desc="back to the game")


def _rollback_to_first(case: TestCase, bridge) -> None:
    _open_settings(bridge)
    bridge.click(Selector(role="button", key="automodpack.management.history", enabled=True), timeout=15.0)
    bridge.wait_screen("ContentHistoryScreen", timeout=30.0)
    bridge.wait_until(lambda g: len(select_elements(g, Selector(role="other", text="Updated"))) >= 2, timeout=20.0, desc="two pack generations listed")
    bridge.click(Selector(role="other", text="Updated", index=1), timeout=15.0)
    bridge.wait_screen("ChangeBrowserScreen", timeout=30.0)
    bridge.click(Selector(role="button", key="automodpack.history.restore", enabled=True), timeout=15.0)
    bridge.wait_until(lambda s: s.get("screenName") in ("UpdatePreviewScreen", "PackConfirmScreen"), timeout=60.0, use_gui=False, desc="rollback review")
    rollback = Selector(role="button", key="automodpack.update.rollbackApply", enabled=True)
    deadline = time.monotonic() + 120.0
    while bridge.state().get("screenName") != "Restart":
        assert time.monotonic() < deadline, f"The rollback did not reach the restart prompt; last screen {bridge.state().get('screenName')!r}"
        name = bridge.state().get("screenName")
        if name in ("UpdatePreviewScreen", "PackConfirmScreen") and select_elements(bridge.gui(), rollback):
            bridge.click(rollback, timeout=15.0)
            bridge.wait_until(lambda s, name=name: s.get("screenName") != name, timeout=60.0, use_gui=False, desc=f"leave {name}")
        time.sleep(0.1)


@scenario(
    "hotwire-live-update",
    description="Hotwire installed: manager updates, a deactivation, an activation and timeline steps in the same game load live, with the clean AutoModpack screen only when a restart is needed",
    groups=("hotwire",),
    loaders=("fabric",),
    min_minecraft=(1, 21, 1),
)
def hotwire_live_update(case: TestCase) -> None:
    marker_rel = _MARKER
    render = case.provider.capabilities.rendered_ui
    client, hotwire_args, fp, v1_jar = _install(case, accepted=True)

    with case.step("boot with v1 loaded next to Hotwire"):
        bridge = _boot(case, client, hotwire_args, render=render)
        log = client.game_log()
        assert re.search(r"- hotwire \d", log), "Hotwire did not load"
        assert "amp_live 1.0.0" in log, "The v1 pack mod did not load"

    with case.step("update v1 to v2, a newer pack mod alone: loaded live, no restart needed"):
        v1_jar.unlink()
        case.stage_server_mod("amp-live-2.0.0.jar", {"modId": "amp_live", "version": "2.0.0", "marker": "v2"})
        _publish(case)
        _run_from_settings(case, bridge, "automodpack.management.update", fp)
        _expect_live(bridge, client, "hotwire_loaded_prompt" if render else None)

    with case.step("roll back to v1 from the pack's history: Hotwire refuses the older mod and the clean restart prompt appears"):
        _rollback_to_first(case, bridge)
        _expect_blocked(bridge, ("can't update in the running game: 1.0.0 is older than the running 2.0.0",), "hotwire_downgrade_waits" if render else None)

    with case.step("update to v3, back to the amp_live 2.0.0 the game runs, and a changed config: nothing to load"):
        case.stage_server_file(marker_rel, "v3\n")
        _publish(case)
        asked = (client.read_game_file("hotwire/logs/latest.log") or "").count("asked to plan")
        _run_from_settings(case, bridge, "automodpack.management.update", fp)
        assert client.read_game_file(marker_rel) == "v3\n", "v3 config did not land"
        _expect_live(bridge, client, "hotwire_current" if render else None)
        assert (client.read_game_file("hotwire/logs/latest.log") or "").count("asked to plan") == asked, "Hotwire was asked about mods the game already runs"

    with case.step("update to v4: a mod named before the jar nesting the library it needs, a mod nesting an older copy and named before the newer one, and a changed config"):
        case.stage_server_mod("amp-extra-1.0.0.jar", {
            "modId": "amp_extra", "version": "1.0.0", "marker": "extra",
            "nested": [{"modId": "amp_extra_lib", "version": "1.0.0", "marker": "lib"}],
        })
        case.stage_server_mod("amp-a-user-1.0.0.jar", {"modId": "amp_user", "version": "1.0.0", "marker": "user", "depends": ["amp_extra_lib"]})
        case.stage_server_mod("amp-b-carrier-1.0.0.jar", {
            "modId": "amp_carrier", "version": "1.0.0", "marker": "carrier",
            "nested": [{"modId": "amp_shared", "version": "1.0.0", "marker": "shared-old"}],
        })
        case.stage_server_mod("amp-shared-2.0.0.jar", {"modId": "amp_shared", "version": "2.0.0", "marker": "shared-new"})
        case.stage_server_file(marker_rel, "v4\n")
        _publish(case)
        _run_from_settings(case, bridge, "automodpack.management.update", fp)
        assert client.read_game_file(marker_rel) == "v4\n", "v4 config did not land"
        _expect_live(bridge, client, "hotwire_restart_optional" if render else None)
        hotwire_log = client.read_game_file("hotwire/logs/latest.log") or ""
        for mod in ("amp_extra", "amp_extra_lib", "amp_user", "amp_carrier", "amp_shared"):
            assert mod in hotwire_log, f"Hotwire's log never names {mod!r}"

    with case.step("update to v5, a changed config alone: the plain optional restart, Hotwire not asked"):
        case.stage_server_file(marker_rel, "v5\n")
        _publish(case)
        asked = (client.read_game_file("hotwire/logs/latest.log") or "").count("asked to plan")
        _run_from_settings(case, bridge, "automodpack.management.update", fp)
        assert client.read_game_file(marker_rel) == "v5\n", "v5 config did not land"
        _expect_restart(bridge)
        assert (client.read_game_file("hotwire/logs/latest.log") or "").count("asked to plan") == asked, "Hotwire was asked about a change with no mods"

    with case.step("deactivate the pack: Hotwire turns its mods off live"):
        _run_from_settings(case, bridge, "automodpack.management.deactivate", fp, confirm_key="automodpack.update.deactivate")
        _expect_live(bridge, client, None)
        hotwire_log = client.read_game_file("hotwire/logs/latest.log") or ""
        assert re.search(r"turning off \[[^]]*amp_live", hotwire_log), "Hotwire did not turn amp_live off"

    with case.step("activate it again in the same game: the mods come back on live"):
        log_before = len(client.game_log())
        _run_from_settings(case, bridge, "automodpack.management.activate", fp)
        _expect_live(bridge, client, None)
        came_back = client.game_log()[log_before:]
        planned = re.search(r"Planning the live load of (\d+) jars, turning off \[\] and back on \[([^]]*)\]", came_back)
        assert planned, f"AutoModpack did not ask for the mods back: {came_back[-2000:]}"
        assert planned[1] == "0" and "amp_live" in planned[2] and "amp_user" in planned[2], f"Not every mod came back on: {planned[0]}"
        assert "Hotwire loaded the modpack's mods" in came_back, "Hotwire did not bring the mods back"

    with case.step("go back on the timeline to before the pack: its mods turn off live"):
        _open_timeline(bridge)
        with_pack = _timeline_events(bridge.gui())[0].split(" | ")[0]
        log_before = len(client.game_log())
        _restore_and_watch(bridge, "Before Live Pack")
        _expect_live(bridge, client, "hotwire_timeline_back" if render else None)
        went_back = client.game_log()[log_before:]
        planned = re.search(r"Planning the live load of (\d+) jars, turning off \[([^]]*)\] and back on \[\]", went_back)
        assert planned and planned[1] == "0", f"Going back did not only turn mods off: {went_back[-2000:]}"
        for mod in ("amp_live", "amp_extra", "amp_user", "amp_carrier", "amp_shared"):
            assert mod in planned[2], f"Going back left {mod} running: {planned[0]}"
        assert client.read_game_file(marker_rel) is None, "The pack's config is still there before the pack"

    with case.step("go forward again to the newest point with the pack: its mods come back on live"):
        _open_timeline(bridge)
        assert "You are here" not in _timeline_events(bridge.gui())[0], "The marker did not move back"
        log_before = len(client.game_log())
        _restore_and_watch(bridge, with_pack)
        _expect_live(bridge, client, None)
        came_back = client.game_log()[log_before:]
        planned = re.search(r"Planning the live load of (\d+) jars, turning off \[\] and back on \[([^]]*)\]", came_back)
        assert planned and planned[1] == "0" and "amp_live" in planned[2] and "amp_user" in planned[2], f"Not every mod came back on: {came_back[-2000:]}"
        assert client.read_game_file(marker_rel) == "v5\n", "The pack's config did not come back"

    with case.step("deactivate it once more, so the next start is the player's own game"):
        _run_from_settings(case, bridge, "automodpack.management.deactivate", fp, confirm_key="automodpack.update.deactivate")
        _expect_live(bridge, client, None)
        client.stop(force=False)

    with case.step("the next start loads none of the pack's mods and still has Hotwire"):
        _boot(case, client, hotwire_args)
        log = client.game_log()
        assert re.search(r"- hotwire \d", log), "Hotwire is gone after the deactivation"
        assert len(re.findall(r"- fabric-api \d", log)) == 1, "The player's Fabric API, which the pack ships too, is gone after the deactivation"
        for mod in ("amp_live", "amp_extra", "amp_user", "amp_carrier", "amp_shared"):
            assert mod not in log, f"A deactivated pack mod still loads: {mod}"
        client.stop(force=False)


@scenario(
    "hotwire-fallbacks",
    description="Hotwire installed but its opening prompt not accepted, then turned off by the JVM flag or too old: AutoModpack shows Hotwire's prompt in its own screen and falls back to a clean restart",
    groups=("hotwire",),
    loaders=("fabric",),
    min_minecraft=(1, 21, 1),
)
def hotwire_fallbacks(case: TestCase) -> None:
    render = case.provider.capabilities.rendered_ui
    client, hotwire_args, fp, v1_jar = _install(case, accepted=False)

    with case.step("update to v2 with Hotwire's opening prompt unaccepted: AutoModpack shows Hotwire's prompt, accepts it, and loads live"):
        bridge = _boot(case, client, hotwire_args, render=render)
        v1_jar.unlink()
        v2_jar = case.stage_server_mod("amp-live-2.0.0.jar", {"modId": "amp_live", "version": "2.0.0", "marker": "v2"})
        _publish(case)
        _run_from_settings(case, bridge, "automodpack.management.update", fp, expect_hotwire_prompt=True)
        _expect_live(bridge, client, "hotwire_prompt" if render else None)
        client.stop(force=False)

    with case.step("update to v3 with the prompt accepted but -Dautomodpack.hotwire=false: the clean restart prompt, no Hotwire line"):
        hotwire = _hotwire_jar(case)
        settings = {"sessionsUnused": 0, "promptAcceptedFor": _major_version(hotwire)}
        client.write_game_file("config/hotwire/settings.json", json.dumps(settings).encode("utf-8"))
        bridge = _boot(case, client, [*hotwire_args, "-Dautomodpack.hotwire=false"])
        assert "amp_live 2.0.0" in client.game_log(), "v2 did not load after the restart"
        v2_jar.unlink()
        case.stage_server_mod("amp-live-3.0.0.jar", {"modId": "amp_live", "version": "3.0.0", "marker": "v3"})
        _publish(case)
        _run_from_settings(case, bridge, "automodpack.management.update", fp, expect_hotwire_prompt=False)
        _expect_restart(bridge)
        hotwire_log = client.read_game_file("hotwire/logs/latest.log") or ""
        assert "asked to plan" not in hotwire_log, "AutoModpack asked Hotwire despite -Dautomodpack.hotwire=false"
        client.stop(force=False)

    with case.step("update to v4 with the released Hotwire, too old to leave the files: blocked restart prompt naming revision 6"):
        (client.game_dir / "mods" / hotwire.name).unlink()
        old = resolve_mod(_OLD_HOTWIRE, target_id=case.target.id)
        client.write_game_file(f"mods/{old.name}", old.read_bytes())
        settings = {"sessionsUnused": 0, "promptAcceptedFor": _major_version(old)}
        client.write_game_file("config/hotwire/settings.json", json.dumps(settings).encode("utf-8"))
        bridge = _boot(case, client, hotwire_args)
        assert "amp_live 3.0.0" in client.game_log(), "v3 did not load after the restart"
        for stale in case.server.server_dir.joinpath("mods").glob("amp-live-*.jar"):
            stale.unlink()
        case.stage_server_mod("amp-live-4.0.0.jar", {"modId": "amp_live", "version": "4.0.0", "marker": "v4"})
        _publish(case)
        _run_from_settings(case, bridge, "automodpack.management.update", fp, expect_hotwire_prompt=False)
        _expect_blocked(bridge, "revision 6", None)
        client.stop(force=False)


@scenario(
    "hotwire-sources",
    description="Hotwire from the pack loads updates live; a Hotwire the player adds and pins later wins over the pack's and survives removing the pack",
    groups=("hotwire",),
    loaders=("fabric",),
    min_minecraft=(1, 21, 1),
)
def hotwire_sources(case: TestCase) -> None:
    hotwire = _hotwire_jar(case)
    fabric_api = resolve_mod(_FABRIC_API, target_id=case.target.id)
    client = case.client("default")
    hotwire_args = [f"-Dhotwire.cacheFolder={(client.client_root / 'hotwire-cache').as_posix()}"]
    pack_mods = case.server.server_dir / "automodpack" / "host-modpack" / "main" / "mods"

    with case.step("stage a pack with Hotwire, Fabric API and one pack mod; the client has only AutoModpack"):
        case.configure_server(connection_mode="HOLEPUNCH", overrides={"modpack": {"name": "Live Pack"}})
        case.stage_server_file(_MARKER, "v1\n")
        v1_jar = case.stage_server_mod("amp-live-1.0.0.jar", {"modId": "amp_live", "version": "1.0.0", "marker": "v1"})
        pack_mods.mkdir(parents=True, exist_ok=True)
        (pack_mods / hotwire.name).write_bytes(hotwire.read_bytes())
        (pack_mods / fabric_api.name).write_bytes(fabric_api.read_bytes())
        settings = {"sessionsUnused": 0, "promptAcceptedFor": _major_version(hotwire)}
        client.write_game_file("config/hotwire/settings.json", json.dumps(settings).encode("utf-8"))

    with case.step("install by joining, then boot with Hotwire loaded from the pack"):
        case.server.start()
        client.start(fast_timers=case.fast_timers, extra_jvm_args=hotwire_args)
        case.server.wait_ready(timeout=float(case.settings["timeouts"]["serverStartSeconds"]))
        fp = wait_for_tls_fingerprint(case, timeout=60.0)
        bridge = client.wait_ready(timeout=float(case.settings["timeouts"]["clientStartSeconds"]))
        bridge.connect(f"{case.server.host}:{case.server.game_port}#amp1={fp}")
        accept_certificate_and_confirm(case, bridge, check_layout=False, fingerprint=fp)
        wait_for_client_file(client, _MARKER, expected_text="v1\n", timeout=120.0)
        client.stop(force=False)
        bridge = _boot(case, client, hotwire_args)
        log = client.game_log()
        assert re.search(r"- hotwire \d", log), "Hotwire from the pack did not load"
        assert "amp_live 1.0.0" in log, "The v1 pack mod did not load"

    with case.step("update the pack mod: Hotwire from the pack loads it live"):
        v1_jar.unlink()
        v2_jar = case.stage_server_mod("amp-live-2.0.0.jar", {"modId": "amp_live", "version": "2.0.0", "marker": "v2"})
        _publish(case)
        _run_from_settings(case, bridge, "automodpack.management.update", fp)
        _expect_live(bridge, client, None)
        client.stop(force=False)

    with case.step("the player adds the same Hotwire and Fabric API jars to mods/ and pins Hotwire: one of each runs"):
        client.write_game_file(f"mods/{hotwire.name}", hotwire.read_bytes())
        client.write_game_file(f"mods/{fabric_api.name}", fabric_api.read_bytes())
        config = client.game_dir / "automodpack" / "client.toml"
        text = config.read_text(encoding="utf-8")
        assert "pinned-mod-ids = []" in text, "client.toml has no empty pin list to fill"
        config.write_text(text.replace("pinned-mod-ids = []", 'pinned-mod-ids = ["hotwire"]'), encoding="utf-8")
        bridge = _boot(case, client, hotwire_args)
        log = client.game_log()
        assert len(re.findall(r"- hotwire \d", log)) == 1, "Hotwire is not loaded exactly once"
        assert len(re.findall(r"- fabric-api \d", log)) == 1, "Fabric API is not loaded exactly once"

    with case.step("update the pack mod: the pin holds and the update loads live"):
        v2_jar.unlink()
        case.stage_server_mod("amp-live-3.0.0.jar", {"modId": "amp_live", "version": "3.0.0", "marker": "v3"})
        _publish(case)
        _run_from_settings(case, bridge, "automodpack.management.update", fp)
        _expect_live(bridge, client, None)

    with case.step("remove the pack: only its own mods go, loaded live"):
        _run_from_settings(case, bridge, "automodpack.management.remove", fp, confirm_key="automodpack.update.remove")
        _expect_live(bridge, client, None)
        assert client.game_file_exists(f"mods/{hotwire.name}"), "Removing the pack deleted the pinned Hotwire"
        assert client.game_file_exists(f"mods/{fabric_api.name}"), "Removing the pack deleted the pinned Hotwire's Fabric API"
        client.stop(force=False)

    with case.step("the next start keeps the player's own Hotwire and the Fabric API it needs"):
        _boot(case, client, hotwire_args)
        log = client.game_log()
        assert len(re.findall(r"- hotwire \d", log)) == 1, "The player's pinned Hotwire did not survive the removal"
        assert len(re.findall(r"- fabric-api \d", log)) == 1, "Fabric API did not survive the removal"
        assert "amp_live" not in log, "A removed pack mod still loads"
        client.stop(force=False)


@scenario(
    "hotwire-only-on-server",
    description="With 'Load packs only while on their server' on: joining loads the pack live, leaving and a kick unload it, a rejoin asks nothing, and the next start ends a visit the game never left",
    groups=("hotwire",),
    loaders=("fabric",),
    min_minecraft=(1, 21, 1),
)
def hotwire_only_on_server(case: TestCase) -> None:
    render = case.provider.capabilities.rendered_ui
    hotwire = _hotwire_jar(case)
    client = case.client("default")
    hotwire_args = [f"-Dhotwire.cacheFolder={(client.client_root / 'hotwire-cache').as_posix()}"]
    review_screens = ("PackConfirmScreen", "UpdatePreviewScreen", "Restart")

    def shoot(name: str) -> None:
        if render:
            bridge.assert_layout_clean()
            time.sleep(0.25)
            bridge.screenshot(name)

    def expect_unloaded(log_before: int) -> None:
        deadline = time.monotonic() + 60.0
        while "Hotwire loaded the modpack's mods" not in client.game_log()[log_before:]:
            assert time.monotonic() < deadline, f"The pack did not unload: {client.game_log()[log_before:][-3000:]}"
            time.sleep(0.1)
        left = client.game_log()[log_before:]
        planned = re.search(r"Planning the live load of (\d+) jars, turning off \[([^]]*)\] and back on \[\]", left)
        assert planned and planned[1] == "0" and "amp_live" in planned[2], f"Leaving did not only turn the pack's mods off: {left[-3000:]}"
        deadline = time.monotonic() + 30.0
        while client.read_game_file(_MARKER) is not None:
            assert time.monotonic() < deadline, "The pack's config is still there after leaving"
            time.sleep(0.1)

    def join(*, reviewed: bool) -> None:
        seen: list[str] = []
        log_before = len(client.game_log())
        bridge.connect(f"{case.server.host}:{case.server.game_port}#amp1={fp}")
        if reviewed:
            bridge.wait_screen("PackConfirmScreen", timeout=60.0)
            # The fixture mod is on no platform, so a rejoin stays quiet only with this answer.
            allow = Selector(key="automodpack.confirm.launchWrites")
            bridge.click(allow, timeout=15.0)
            bridge.wait_until(lambda g: any(e.get("checked") for e in select_elements(g, allow)), timeout=10.0, desc="allow unverified mods from now on")
            accept_certificate_and_confirm(case, bridge, check_layout=False, fingerprint=fp)
        shot = False
        deadline = time.monotonic() + 120.0
        while not (state := bridge.state()).get("inWorld"):
            name = state.get("screenName") or ""
            if name not in seen:
                seen.append(name)
            if name == "DownloadScreen" and reviewed and not shot and _has_key(bridge.gui(), "automodpack.progress.loading_mods"):
                shoot("visit_loading_mods")
                shot = True
            assert time.monotonic() < deadline, f"The join did not reach the world; screens: {seen}"
            time.sleep(0.02)
        assert not reviewed or "Restart" not in seen, f"A visit asked for a restart: {seen}"
        assert reviewed or not set(seen) & set(review_screens), f"Rejoining an unchanged pack asked again: {seen}"
        assert "Hotwire loaded the modpack's mods" in client.game_log()[log_before:], "The join did not load the pack live"
        assert client.read_game_file(_MARKER) == "v1\n", "The pack's config is missing on its server"

    with case.step("stage a pack with one mod and a config, and turn the setting on in the client's settings"):
        case.configure_server(connection_mode="HOLEPUNCH", overrides={"modpack": {"name": "Live Pack"}})
        case.stage_server_file(_MARKER, "v1\n")
        case.stage_server_mod("amp-live-1.0.0.jar", {"modId": "amp_live", "version": "1.0.0", "marker": "v1"})
        fabric_api = resolve_mod(_FABRIC_API, target_id=case.target.id)
        for mod in (hotwire, fabric_api):
            client.write_game_file(f"mods/{mod.name}", mod.read_bytes())
        case.stage_server_file(f"mods/{fabric_api.name}", fabric_api.read_bytes())
        settings = {"sessionsUnused": 0, "promptAcceptedFor": _major_version(hotwire)}
        client.write_game_file("config/hotwire/settings.json", json.dumps(settings).encode("utf-8"))
        case.server.start()
        bridge = _boot(case, client, hotwire_args, render=render)
        case.server.wait_ready(timeout=float(case.settings["timeouts"]["serverStartSeconds"]))
        fp = wait_for_tls_fingerprint(case, timeout=60.0)
        config = client.game_dir / "automodpack" / "client.toml"
        text = config.read_text(encoding="utf-8")
        assert "load-packs-only-on-their-server = false" in text, "client.toml does not turn the setting off by default"
        config.write_text(text.replace("load-packs-only-on-their-server = false", "load-packs-only-on-their-server = true"), encoding="utf-8")
        _back_to_manager(bridge)
        bridge.click(Selector(role="button", key="automodpack.clientSettings.title", enabled=True), timeout=15.0)
        bridge.wait_screen("ClientSettingsScreen", timeout=30.0)
        shoot("visit_setting")

    with case.step("join: the review, then the pack loads live and the world opens without a summary"):
        join(reviewed=True)

    with case.step("leave: the pack unloads and the game is as before"):
        log_before = len(client.game_log())
        bridge.disconnect()
        expect_unloaded(log_before)
        assert bridge.state().get("screenName") in ("TitleScreen", "LeavingScreen"), "Leaving opened a review"

    with case.step("rejoin: no review, straight into the world"):
        join(reviewed=False)

    with case.step("a kick shows its reason and the pack unloads behind it"):
        log_before = len(client.game_log())
        player_name, _ = offline_identity(client.name)
        assert case.server.rcon(f"kick {player_name} amp-kicked").returncode == 0
        bridge.wait_screen("DisconnectedScreen", timeout=30.0)
        expect_unloaded(log_before)
        assert bridge.state().get("screenName") == "DisconnectedScreen", "The unload replaced the kick reason"
        shoot("visit_kicked")

    with case.step("leave and rejoin at once: the join waits for the unload"):
        join(reviewed=False)
        bridge.disconnect()
        join(reviewed=False)

    with case.step("kill the game on the server: the next start is the player's own game"):
        client.stop(force=True)
        assert client.read_game_file(_MARKER) == "v1\n", "The killed game had already unloaded the pack"
        bridge = _boot(case, client, hotwire_args)
        log = client.game_log()
        assert "amp_live" not in re.sub(r"(?m)^.*(Ending the last session|Planning).*$", "", log).split("Loading ", 1)[-1].split("Setting user", 1)[0], "The next start still loads the pack"
        assert client.read_game_file(_MARKER) is None, "The pack's config is still there after the restart"
        assert client.game_file_exists(f"mods/{hotwire.name}") and client.game_file_exists(f"mods/{fabric_api.name}"), "The player's own mods are gone"
        client.stop(force=False)


class _Recording:

    def __init__(self, proc: subprocess.Popen, raw: Path, out: Path, ffmpeg: str):
        self.proc, self.raw, self.out, self.ffmpeg = proc, raw, out, ffmpeg


def _start_xvfb_recording(client, out_path: Path) -> _Recording | None:
    proc = getattr(client, "_proc", None)
    argv = list(getattr(proc, "argv", None) or ())
    display = argv[argv.index("-n") + 1] if "-n" in argv[:-1] else None
    screen = next((m for a in argv if (m := re.search(r"-screen \d+ (\d+)x(\d+)", a))), None)
    ffmpeg = shutil.which("ffmpeg")
    if not display or not screen or not ffmpeg:
        return None
    out_path.parent.mkdir(parents=True, exist_ok=True)
    raw = out_path.with_name(out_path.stem + ".screen.mkv")
    grab = subprocess.Popen(
        [
            ffmpeg, "-y", "-loglevel", "warning",
            "-f", "x11grab", "-draw_mouse", "0", "-framerate", "24", "-video_size", f"{screen[1]}x{screen[2]}",
            "-i", f":{display}+0,0",
            "-c:v", "libx264", "-preset", "ultrafast", "-crf", "16",
            str(raw),
        ],
        stdin=subprocess.PIPE,
        stdout=subprocess.DEVNULL,
        stderr=subprocess.DEVNULL,
    )
    return _Recording(grab, raw, out_path, ffmpeg)


def _stop_xvfb_recording(rec: _Recording | None) -> None:
    if rec is None:
        return
    try:
        if rec.proc.stdin:
            rec.proc.stdin.write(b"q\n")
            rec.proc.stdin.flush()
        rec.proc.wait(timeout=15)
    except (OSError, subprocess.TimeoutExpired):
        rec.proc.terminate()
        try:
            rec.proc.wait(timeout=5)
        except subprocess.TimeoutExpired:
            rec.proc.kill()
    if not rec.raw.exists():
        return
    detect = subprocess.run(
        [rec.ffmpeg, "-i", str(rec.raw), "-vf", "cropdetect=limit=16:round=2:reset=0", "-f", "null", "-"],
        capture_output=True, text=True, check=False,
    )
    crops = re.findall(r"crop=(\d+:\d+:\d+:\d+)", detect.stderr)
    crop = ["-vf", f"crop={crops[-1]}"] if crops else []
    subprocess.run(
        [
            rec.ffmpeg, "-y", "-loglevel", "warning", "-i", str(rec.raw), *crop,
            "-c:v", "libx264", "-preset", "veryfast", "-crf", "20", "-pix_fmt", "yuv420p", str(rec.out),
        ],
        check=True,
    )
    rec.raw.unlink()


_VERIFIED_MODS = {
    "appleskin": {
        "url": {
            "1.21.11-fabric": "https://cdn.modrinth.com/data/EsAfCjCV/versions/59ti1rvg/appleskin-fabric-mc1.21.11-3.0.8.jar",
            "26.1-fabric": "https://cdn.modrinth.com/data/EsAfCjCV/versions/zLlqqiTA/appleskin-fabric-mc26.1.2-3.0.10.jar",
            "26.2-fabric": "https://cdn.modrinth.com/data/EsAfCjCV/versions/uo5bAN1Y/appleskin-fabric-mc26.2-3.0.10.jar",
            "26.3-fabric": "https://cdn.modrinth.com/data/EsAfCjCV/versions/PHjDtQay/appleskin-fabric-mc26.3-3.0.10.jar",
            "26.4-fabric": "https://cdn.modrinth.com/data/EsAfCjCV/versions/isur8gjV/appleskin-fabric-mc26.4-3.0.10.jar",
        },
        "sha512": {
            "1.21.11-fabric": "d32206cb8d6fac7f0b579f7269203135777283e1639ccb68f8605e9f5469b5b54305fd36ba82c64b48b89ae4f1a38501bfb5827284520c3ec622d95edcfa34de",
            "26.1-fabric": "eacb134cc9e03a4fd870c3e75fedd3fba6ef9bf1611dcff5b89f0d35b22bda5709f085436ac071c018cf7d3e5a54c9783477c4f091d4ded74deb5292f25f5644",
            "26.2-fabric": "ddf31d8fe239f66760632606221a9ea55d31907a9f7f8667331929cad348457ec2199cb90d410ee1a06e36bafc01a3bf152a06fd3c9b9e46f50841240875832b",
            "26.3-fabric": "17d257af419b7530aa8617c2e8c0e4bbfabcf888f26655790e0188e7957e0bcd931f85f9a4c69fd27e889dee5082cf7b2b8741a14a6ed4425e9ef4bfe13a8b8c",
            "26.4-fabric": "385a0142faf58f37a8c821ce3166a524ec21e6b86fc59cda02a142cab9b7f54206dddc59082f9524329727d56f5374f7b2c96eedd14099e642b525a53cec8212",
        },
    },
    "entityculling": {
        "url": {
            "1.21.11-fabric": "https://cdn.modrinth.com/data/NNAgCjsB/versions/TEVSrwME/entityculling-fabric-1.12.3-mc1.21.11.jar",
            "26.1-fabric": "https://cdn.modrinth.com/data/NNAgCjsB/versions/kqX6zOWX/entityculling-fabric-1.12.3-mc26.1.jar",
            "26.2-fabric": "https://cdn.modrinth.com/data/NNAgCjsB/versions/Ninn8CgH/entityculling-fabric-1.12.3-mc26.2.jar",
            "26.3-fabric": "https://cdn.modrinth.com/data/NNAgCjsB/versions/GhNW7PQ9/entityculling-fabric-1.12.3-mc26.3.jar",
            "26.4-fabric": "https://cdn.modrinth.com/data/NNAgCjsB/versions/kPeEL9g4/entityculling-fabric-1.12.3-mc26.4.jar",
        },
        "sha512": {
            "1.21.11-fabric": "9a69ae25c533997be328954819393c58ec33682f9d3d0eae5fe006753542e1708e8146298a800170a27c128444d434479e5d97963be66fee30131ed47e04dbdf",
            "26.1-fabric": "540236483cd7d7aaaad6abb92ff036790f6cffbea6b1a30582c656bd7524b3f1c78ecaaa8b632dde026a45e5e15beab386a361169650b3d4d9940465252707f2",
            "26.2-fabric": "38c8648762062722f510ff7c61cba6e5c03dbaa601566d9752611eb699964a21637de6ffb910337cc173cf35cb28f8ecf6be34394e27b6722a00175b77335f44",
            "26.3-fabric": "a24630490778a954c48965e5ded3fe9f095389cd5617b839bb95365cd6fdb2b0cf371df693cd9f71d1e9027fefcbd6161f748d959981ebdd4e6b66b3eeeb41e4",
            "26.4-fabric": "5daf2bded02d9c6648bea87febe9d2d5a870b66c36057543126bfb16efe10201ade14fd86a0627c4216f080c2f1cee405217205595d0cba51ef593e5de39d44f",
        },
    },
    "modmenu": {
        "url": {
            "1.21.11-fabric": "https://cdn.modrinth.com/data/mOgUt4GM/versions/fgxpDAZu/modmenu-17.1.0-beta.2.jar",
            "26.1-fabric": "https://cdn.modrinth.com/data/mOgUt4GM/versions/CKhti9T9/modmenu-18.1.0-beta.2.jar",
            "26.2-fabric": "https://cdn.modrinth.com/data/mOgUt4GM/versions/tYTaNv6M/modmenu-20.0.5.jar",
            "26.3-fabric": "https://cdn.modrinth.com/data/mOgUt4GM/versions/l3vdx2pJ/modmenu-21.0.3.jar",
            "26.4-fabric": "https://cdn.modrinth.com/data/mOgUt4GM/versions/YGfRZrvk/modmenu-22.0.0-rc.3.jar",
        },
        "sha512": {
            "1.21.11-fabric": "fe97d4856d27497866da6e5dae9ac426e5b9922426f9e2d8f3e41b651e1fdd932d28c72fcb53b326ce0975e185f31e0912019d8326976f42337cb26f6b23a856",
            "26.1-fabric": "219b649bcbaf99ff126244bb7af83be647132ed23b30d56bc48e74d659eb4d556978a168ac1b3ecaf4c00bd497964e98cea4028410f5d659ce5d3344e2c467d4",
            "26.2-fabric": "2b33d7977575428211a9ed9c9a26da68e862475d2e3ba6439758557cd9579c48672549a721b4978e953b5ab420cc1fc9de84642f71ef5e4bbd2d97b56fa72a5f",
            "26.3-fabric": "571e6426c5b1c1ef948a7d98d42a57c24db115ac95ee9da9cab6a48cd153687fd51d248565ab501b6b042a6fbb436ee362b647a1adac887313f0c36492b6005b",
            "26.4-fabric": "98e752119c77a9bc2ff455edfff0c011ca7de94f3fc3121fb9cd397addb920d5d5196b64cd2d37f9ee87df4fa59a515b80ae58b7aa1a97e63554ce49b36e9db3",
        },
    },
    "ferritecore": {
        "url": {
            "1.21.11-fabric": "https://cdn.modrinth.com/data/uXXizFIs/versions/Ii0gP3D8/ferritecore-8.2.0-fabric.jar",
            "26.1-fabric": "https://cdn.modrinth.com/data/uXXizFIs/versions/d5ddUdiB/ferritecore-9.0.0-fabric.jar",
            "26.2-fabric": "https://cdn.modrinth.com/data/uXXizFIs/versions/d5ddUdiB/ferritecore-9.0.0-fabric.jar",
            "26.3-fabric": "https://cdn.modrinth.com/data/uXXizFIs/versions/d5ddUdiB/ferritecore-9.0.0-fabric.jar",
            "26.4-fabric": "https://cdn.modrinth.com/data/uXXizFIs/versions/d5ddUdiB/ferritecore-9.0.0-fabric.jar",
        },
        "sha512": {
            "1.21.11-fabric": "3210926a82eb32efd9bcebabe2f6c053daf5c4337eebc6d5bacba96d283510afbde646e7e195751de795ec70a2ea44fef77cb54bf22c8e57bb832d6217418869",
            "26.1-fabric": "d81fa97e11784c19d42f89c2f433831d007603dd7193cee45fa177e4a6a9c52b384b198586e04a0f7f63cd996fed713322578bde9a8db57e1188854ae5cbe584",
            "26.2-fabric": "d81fa97e11784c19d42f89c2f433831d007603dd7193cee45fa177e4a6a9c52b384b198586e04a0f7f63cd996fed713322578bde9a8db57e1188854ae5cbe584",
            "26.3-fabric": "d81fa97e11784c19d42f89c2f433831d007603dd7193cee45fa177e4a6a9c52b384b198586e04a0f7f63cd996fed713322578bde9a8db57e1188854ae5cbe584",
            "26.4-fabric": "d81fa97e11784c19d42f89c2f433831d007603dd7193cee45fa177e4a6a9c52b384b198586e04a0f7f63cd996fed713322578bde9a8db57e1188854ae5cbe584",
        },
    },
}


@scenario(
    "hotwire-live-sync",
    description="Joining loads Mod Menu live, a publish in play loads EntityCulling live, and a forced update goes through the configuration phase",
    groups=("hotwire",),
    loaders=("fabric",),
    min_minecraft=(1, 21, 11),
)
def hotwire_live_sync(case: TestCase) -> None:
    record_env = os.environ.get("AUTOMODPACK_RECORD_VIDEO", "").strip()
    record_path = Path(record_env) if record_env else None
    pacing = 3.0 if record_path else 0.0
    render = case.provider.capabilities.rendered_ui or record_path is not None

    def beat(seconds: float = pacing) -> None:
        if seconds > 0:
            time.sleep(seconds)

    def show_mod_menu(bridge, mod: str, shot: str) -> None:
        bridge.pause()
        bridge.click(Selector(role="button", key="modmenu.title", enabled=True), timeout=15.0)
        try:
            gui = bridge.wait_until(
                lambda g: g if mod in (g.get("listEntries") or ()) else None, timeout=15.0, desc=f"Mod Menu lists {mod}"
            )
        except TimeoutError as e:
            raise AssertionError(f"Mod Menu does not list {mod}: {bridge.gui().get('listEntries')}") from e
        assert gui.get("screenClass", "").endswith(".ModsScreen"), f"Expected Mod Menu, got {gui.get('screenClass')}"
        beat(2.5)
        if render:
            bridge.screenshot(shot)
        for _ in range(2):
            bridge.key(256)
            beat(0.5)
        bridge.wait_until(lambda s: not s.get("screenName"), timeout=15.0, use_gui=False, desc="back in the game")

    def show_chat(bridge, shot: str) -> None:
        if not render:
            return
        bridge.open_chat("")
        bridge.wait_until(lambda s: bool(s.get("screenName")), timeout=15.0, use_gui=False, desc="open chat screen")
        beat(1.0)
        bridge.screenshot(shot)
        bridge.key(256)
        bridge.wait_until(lambda s: not s.get("screenName"), timeout=15.0, use_gui=False, desc="close chat screen")

    def run_in_chat(bridge, command: str) -> None:
        bridge.open_chat(command)
        bridge.wait_until(lambda s: bool(s.get("screenName")), timeout=15.0, use_gui=False, desc="open chat screen")
        beat(2.0)
        bridge.key(257)
        bridge.wait_until(lambda s: not s.get("screenName"), timeout=15.0, use_gui=False, desc=f"submit {command}")

    hotwire = _hotwire_jar(case)
    client = case.client("default")
    hotwire_args = [f"-Dhotwire.cacheFolder={(client.client_root / 'hotwire-cache').as_posix()}"]

    appleskin = resolve_mod(_VERIFIED_MODS["appleskin"], target_id=case.target.id)
    entityculling = resolve_mod(_VERIFIED_MODS["entityculling"], target_id=case.target.id)
    modmenu = resolve_mod(_VERIFIED_MODS["modmenu"], target_id=case.target.id)
    ferritecore = resolve_mod(_VERIFIED_MODS["ferritecore"], target_id=case.target.id)

    with case.step("stage v1 with verified Modrinth mod (AppleSkin) and install it with Hotwire kept"):
        case.configure_server(connection_mode="HOLEPUNCH", overrides={"modpack": {"name": "Live Pack"}})
        case.stage_server_file(_MARKER, "v1\n")
        case.stage_server_file(f"mods/{appleskin.name}", appleskin.read_bytes())
        client.write_game_file(f"mods/{hotwire.name}", hotwire.read_bytes())
        fabric_api = resolve_mod(_FABRIC_API, target_id=case.target.id)
        client.write_game_file(f"mods/{fabric_api.name}", fabric_api.read_bytes())
        case.stage_server_file(f"mods/{fabric_api.name}", fabric_api.read_bytes())
        client.write_game_file(
            "config/hotwire/settings.json",
            json.dumps({"sessionsUnused": 0, "promptAcceptedFor": _major_version(hotwire)}).encode("utf-8"),
        )
        case.server.start()
        client.start(fast_timers=case.fast_timers, extra_jvm_args=hotwire_args)
        case.server.wait_ready(timeout=float(case.settings["timeouts"]["serverStartSeconds"]))
        fp = wait_for_tls_fingerprint(case, timeout=60.0)
        bridge = client.wait_ready(timeout=float(case.settings["timeouts"]["clientStartSeconds"]))
        bridge.connect(f"{case.server.host}:{case.server.game_port}#amp1={fp}")
        bridge.wait_screen("PackConfirmScreen", timeout=60.0)
        keep = Selector(text="you added")
        bridge.wait_until(lambda g: any(not e.get("checked") for e in select_elements(g, keep)), timeout=10.0, desc="keep my mods unchecked by default")
        accept_certificate_and_confirm(case, bridge, check_layout=False, fingerprint=fp)
        wait_for_client_file(client, _MARKER, expected_text="v1\n", timeout=120.0)
        client.stop(force=False)

    recorder: _Recording | None = None
    try:
        with case.step("Act 1: publish verified Mod Menu before join -> clean UpdatePreview -> Hotwire loads -> summary screen with Continue -> straight into Play"):
            case.stage_server_file(f"mods/{modmenu.name}", modmenu.read_bytes())
            _publish(case)
            bridge = _boot(case, client, hotwire_args, render=render)
            if record_path is not None:
                recorder = _start_xvfb_recording(client, record_path)
            assert re.search(r"- hotwire \d", client.game_log()), "Hotwire did not load"
            beat(2.0)
            bridge.connect(f"{case.server.host}:{case.server.game_port}#amp1={fp}")
            bridge.wait_screen("UpdatePreviewScreen", timeout=60.0)
            beat(3.0)
            _accept_update(case, bridge, fp)
            bridge.wait_screen("Restart", timeout=60.0)
            gui = bridge.gui()
            assert _has_key(gui, "automodpack.restart.hotwireLoaded"), f"Expected Hotwire loaded summary, got: {_rows(gui)}"
            beat(3.5)
            bridge.click(Selector(role="button", key="automodpack.restart.continue", enabled=True), timeout=15.0)
            bridge.wait_until(lambda s: bool(s.get("inWorld")), timeout=90.0, use_gui=False, desc="enter Play directly after Continue")
            player_name, _ = offline_identity(client.name)
            assert case.server.rcon(f"op {player_name}").returncode == 0
            beat(2.5)
            show_mod_menu(bridge, "Mod Menu", "hotwire-live-sync-modmenu-after-join")

        with case.step("Act 2: stage verified EntityCulling -> /amp gen in client chat -> silent Hotwire live apply in Play with zero disconnect"):
            log_before = len(client.game_log())
            case.stage_server_file(f"mods/{entityculling.name}", entityculling.read_bytes())
            run_in_chat(bridge, "/amp gen")
            deadline = time.monotonic() + 120.0
            while time.monotonic() < deadline:
                assert bridge.state().get("inWorld"), "Player left the world during silent live apply!"
                if "Hotwire loaded the modpack's mods" in client.game_log()[log_before:]:
                    break
                time.sleep(0.25)
            else:
                raise AssertionError("Silent Hotwire live apply did not complete in Play for EntityCulling")
            deadline = time.monotonic() + 30.0
            while "Live Pack updated." not in client.game_log()[log_before:]:
                assert time.monotonic() < deadline, "The updated chat line did not appear in the client log"
                time.sleep(0.25)
            beat(1.0)
            show_chat(bridge, "hotwire-live-sync-chat-updated")
            beat(2.5)
            show_mod_menu(bridge, "EntityCulling", "hotwire-live-sync-modmenu-after-live-load")

        with case.step("Act 3: stage FerriteCore + a config -> /amp gen -> update-ready chat line -> /amp gen force -> configuration phase -> UpdatePreview -> summary screen"):
            log_before = len(client.game_log())
            case.stage_server_file(f"mods/{ferritecore.name}", ferritecore.read_bytes())
            case.stage_server_file(_MARKER, "v2\n")
            run_in_chat(bridge, "/amp gen")
            deadline = time.monotonic() + 120.0
            while time.monotonic() < deadline:
                if "Live Pack update ready." in client.game_log()[log_before:]:
                    break
                time.sleep(0.25)
            else:
                raise AssertionError("The update-ready chat line did not appear in the client log")
            beat(1.0)
            show_chat(bridge, "hotwire-live-sync-chat-update-ready")
            beat(2.0)
            run_in_chat(bridge, "/amp gen force")
            bridge.wait_screen("UpdatePreviewScreen", timeout=60.0)
            beat(3.0)
            _accept_update(case, bridge, fp)
            bridge.wait_screen("Restart", timeout=60.0)
            gui = bridge.gui()
            assert _has_key(gui, "automodpack.restart.hotwireBlocked"), f"Expected Hotwire blocked summary, got: {_rows(gui)}"
            beat(3.5)
    finally:
        _stop_xvfb_recording(recorder)
        client.stop(force=False)
