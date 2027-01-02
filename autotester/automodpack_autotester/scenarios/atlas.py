"""UI atlas: walk every AutoModpack screen and variant, capturing each at every atlas size (see ../atlas.py)."""
from __future__ import annotations

import hashlib
import json
import random
import shutil
import ssl
import threading
import time
import urllib.error
import urllib.request
import zipfile
from pathlib import Path

from .. import atlas
from ..bridge import BridgeClient, Selector, select_elements
from ..harness import TestCase
from ..hmc import offline_identity
from ..mods import resolve_mod
from . import rcon_generate, scenario, wait_for_tls_fingerprint
from .characterize import _clean_up, _object_rel, _open_clean_up, _write_install_bootstrap
from .groups import _rewrite_installed_mc_version, _row_texts, _stage_group_file
from .offline import _click_first, create_singleplayer_world, host_content_token, open_server_screen, publish_from_screen, run_command, wait_until_in_world

GROUPS = {
    "modpack": {"name": "All The Chaos", "auto-exclude-server-side-mods": "METADATA"},
    "categories": {
        "shaders": {"name": "Shaders", "description": "Pick one shader pack or leave disabled", "pick": "AT_MOST_ONE"},
        "extras": {"name": "Extras", "description": "Optional client-side enhancements", "pick": "ANY"},
    },
    "groups": {
        "main": {"selection": "REQUIRED", "from-server": []},
        "complementary": {"name": "Complementary Reimagined", "description": "Balanced lighting", "category": "shaders", "selection": "RECOMMENDED"},
        "bsl": {"name": "BSL Shaders", "description": "Warm stylized shaders", "category": "shaders", "selection": "OPTIONAL"},
        "minimap": {"name": "Xaero's Minimap", "description": "HUD map and waypoints", "category": "extras", "selection": "RECOMMENDED"},
        "zoom": {"name": "Zoomify", "description": "Smooth spyglass zoom", "category": "extras", "selection": "RECOMMENDED"},
        "audio": {"name": "Ambient Sounds", "description": "Biome soundscape overhaul", "category": "extras", "selection": "OPTIONAL"},
    },
}
GROUP_IDS = ("main", "complementary", "bsl", "minimap", "zoom", "audio")
# A mod Modrinth has. It is only reviewed, never loaded, so one build serves every target.
_LISTED_MOD = {
    "url": "https://cdn.modrinth.com/data/EsAfCjCV/versions/PHjDtQay/appleskin-fabric-mc26.3-3.0.10.jar",
    "sha512": "17d257af419b7530aa8617c2e8c0e4bbfabcf888f26655790e0188e7957e0bcd931f85f9a4c69fd27e889dee5082cf7b2b8741a14a6ed4425e9ef4bfe13a8b8c",
}
_LEFTOVER = "a cached file no timeline point needs\n"


def _missing_instance(client, folder: Path, content: str) -> str:
    """Leaves what an instance keeps in the shared storage once it is not in `folder` any more and returns the file only it needs."""
    owner = hashlib.sha1(str(folder).encode()).hexdigest()
    receipt = {"ownerId": owner, "component": "client", "ownerPath": str(folder), "objectHashes": [hashlib.sha1(content.encode()).hexdigest()]}
    client.write_game_file(f"automodpack/object-owners/{owner}.client.json", json.dumps(receipt).encode())
    client.write_game_file(_object_rel(content), content.encode())
    return _object_rel(content)


def _shoot_scrolled(bridge: BridgeClient, screen: str, over: str) -> None:
    """Scrolls the box holding the visible line `over` to its end and shoots once at the default size."""
    line = select_elements(bridge.gui(), Selector(text=over))
    assert line, f"{screen}: no visible line {over!r} to scroll over"
    bridge.scroll(-1000.0, element_id=line[0]["id"])
    _shoot_once(bridge, f"{screen}-scrolled")


def _shoot(bridge: BridgeClient, screen: str, *, clean: bool = True) -> None:
    if clean:
        bridge.assert_layout_clean()
    time.sleep(0.25)
    atlas.capture(bridge, screen)


def _shoot_file_page(bridge: BridgeClient) -> None:
    """Without room for the details beside the list, a click opens them on a page of their own and Back returns."""
    atlas.resize(bridge, 427, 240)
    # The file picked beside the list is still open.
    bridge.click(Selector(role="button", key="automodpack.back"), timeout=15.0)
    mod = Selector(role="other", text="mods/sodium-fabric")
    bridge.click(mod, timeout=15.0)
    bridge.wait_until(lambda g: select_elements(g, Selector(text="JellySquid, IMS212")), timeout=5.0, desc="the file's own page")
    bridge.assert_layout_clean()
    time.sleep(0.25)
    bridge.screenshot("browser-links-page__427x240")
    bridge.click(Selector(role="button", key="automodpack.back"), timeout=15.0)
    bridge.wait_until(lambda g: select_elements(g, mod), timeout=5.0, desc="the list again")
    atlas.resize(bridge, *atlas.DEFAULT_SIZE)


def _check_details_follow_selection(bridge: BridgeClient) -> None:
    """The details show what is inside the selected file, and leave the screen once a filter hides it."""
    sha1 = Selector(role="button", text="sha1 ")
    assert select_elements(bridge.gui(), sha1), "a selected file must show its hash"
    bridge.wait_until(lambda g: select_elements(g, Selector(text="JellySquid, IMS212")), timeout=5.0, desc="the mod's own words")
    bridge.click(Selector(role="other", text="config/sodium-options.json"), timeout=15.0)
    bridge.wait_until(lambda g: select_elements(g, Selector(text="weather_quality")), timeout=5.0, desc="the changed lines")
    _shoot(bridge, "browser-links-config")
    bridge.click(Selector(role="other", text="mods/chaos-tweaks"), timeout=15.0)
    _shoot(bridge, "browser-links-not-here")
    bridge.click(Selector(role="button", text="Filter", enabled=True), timeout=15.0)
    _shoot_once(bridge, "browser-menu-open")
    bridge.click(Selector(role="other", text="From Modrinth or CurseForge", enabled=True), timeout=15.0)
    bridge.wait_until(lambda g: not select_elements(g, Selector(role="other", text="mods/chaos-tweaks")), timeout=5.0, desc="the filter hides the mod")
    assert not select_elements(bridge.gui(), sha1), "a filtered-out file must not leave its hash behind"
    _shoot_once(bridge, "browser-filtered")


def _check_save_follows_changes(bridge: BridgeClient) -> None:
    """Save only offers itself while the choice differs from the installed one."""
    save = Selector(role="button", key="automodpack.selection.save", enabled=True)
    assert not select_elements(bridge.gui(), save), "nothing changed, so there is nothing to save"
    bridge.click(Selector(role="other", text="Ambient Sounds"), timeout=15.0)
    bridge.wait_until(lambda g: select_elements(g, save), timeout=5.0, desc="a changed choice can be saved")
    bridge.click(Selector(role="button", key="automodpack.selection.resetCategory", enabled=True), timeout=15.0)
    bridge.wait_until(lambda g: not select_elements(g, save), timeout=5.0, desc="the reset choice has nothing to save")


def _shoot_once(bridge: BridgeClient, screen: str) -> None:
    time.sleep(0.25)
    bridge.screenshot(f"{screen}__{atlas.DEFAULT_SIZE[0]}x{atlas.DEFAULT_SIZE[1]}")


# Markdown patch notes, long enough (about 80 lines) to wrap and to scroll every surface that shows them.
PATCH_NOTES = """# All The Chaos 1.4
## Added
- **Sky Tweaks** group with *brighter* sunsets, see [the wiki](https://example.com/chaos/sky_tweaks)
- Faster chunk loading in `config/atlas.txt` for players on slow connections who join during peak hours
  - nested detail under the item
1. ~~Old lighting fix~~ removed

> Restart once after updating.

```
[client]
  render_distance = 12
```

## Updated
""" + "\n".join(f"- `pack-mod-{i:02d}` to its latest release for this Minecraft version" for i in range(1, 61)) + "\n"


def _unverified_jar(path: Path, marker: str) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    with zipfile.ZipFile(path, "w") as zf:
        zf.writestr("META-INF/MANIFEST.MF", f"Manifest-Version: 1.0\nX-Atlas: {marker}\n")


def _named_mod(path: Path, mod_id: str, name: str, version: str = "1") -> None:
    """An empty mod every loader can name."""
    path.parent.mkdir(parents=True, exist_ok=True)
    toml = f'modLoader = "lowcodefml"\nloaderVersion = "[1,)"\nlicense = "MIT"\n[[mods]]\nmodId = "{mod_id}"\nversion = "{version}"\ndisplayName = "{name}"\n'
    with zipfile.ZipFile(path, "w") as zf:
        zf.writestr("fabric.mod.json", json.dumps({"schemaVersion": 1, "id": mod_id, "version": version, "name": name}))
        zf.writestr("META-INF/mods.toml", toml)
        zf.writestr("META-INF/neoforge.mods.toml", toml)


MANAGE_EDITABLE = ["config/main.txt", "config/main-keys.txt"]
MANAGE_MERGED = "config/main-video.properties"


def _overrides(*, editable: list[str] | None = None) -> dict:
    overrides = json.loads(json.dumps(GROUPS))
    if editable is not None:
        overrides["modpack"]["editable"] = editable
        overrides["groups"]["main"]["editable"] = [*editable, MANAGE_MERGED]
        overrides["groups"]["main"]["merge"] = [MANAGE_MERGED]
    return overrides


def _stage_pack(case: TestCase, *, editable: list[str] | None = None) -> None:
    case.configure_server(connection_mode="HOLEPUNCH", overrides=_overrides(editable=editable))
    for gid in GROUP_IDS:
        _stage_group_file(case.server.server_dir, gid, f"{gid}-content\n")


def _boot_with_server(case: TestCase, client_name: str = "default", *, fast_timers: bool = True):
    client = case.client(client_name)
    case.server.start()
    client.start(fast_timers=fast_timers, render=True)
    case.server.wait_ready(timeout=float(case.settings["timeouts"]["serverStartSeconds"]))
    fp = wait_for_tls_fingerprint(case, timeout=60.0)
    bridge = client.wait_ready(timeout=float(case.settings["timeouts"]["clientStartSeconds"]))
    return client, bridge, fp


def _join(case: TestCase, bridge: BridgeClient, fp: str) -> None:
    bridge.connect(f"{case.server.host}:{case.server.game_port}#amp1={fp}")


def _after_fingerprint(bridge: BridgeClient, fp: str, wanted: tuple[str, ...], *, timeout: float = 60.0) -> str:
    """Waits for one of `wanted`, answering a fingerprint check on the way."""
    names = (*wanted, "FingerprintVerificationScreen")
    bridge.wait_until(lambda s: s.get("screenName") in names, timeout=timeout, use_gui=False, desc=f"one of {wanted}")
    if bridge.state().get("screenName") == "FingerprintVerificationScreen":
        bridge.type_text(Selector(role="textfield"), fp, timeout=10.0)
        bridge.click(Selector(role="button", key="automodpack.validation.verify", enabled=True), timeout=15.0)
        bridge.wait_until(lambda s: s.get("screenName") in wanted, timeout=timeout, use_gui=False, desc=f"one of {wanted}")
    return str(bridge.state().get("screenName"))


def _install(case: TestCase, bridge: BridgeClient, fp: str) -> None:
    _join(case, bridge, fp)
    bridge.wait_screen("PackConfirmScreen", timeout=60.0)
    _download(bridge)


def _download(bridge: BridgeClient) -> None:
    bridge.click(Selector(role="button", key="automodpack.firstConnect.download", enabled=True), timeout=30.0)
    bridge.wait_until(
        lambda s: s.get("screenName") in ("JoinMultiplayerScreen", "TitleScreen", "DisconnectedScreen", "Restart") or s.get("inWorld"),
        timeout=120.0,
        use_gui=False,
        desc="install completes",
    )


def _leave_restart(bridge: BridgeClient) -> None:
    if bridge.state().get("screenName") == "Restart":
        bridge.click(Selector(role="button", key="automodpack.restart.cancel", enabled=True), timeout=15.0)
        bridge.wait_until(lambda s: s.get("screenName") != "Restart", timeout=30.0, use_gui=False, desc="restart prompt dismissed")


def _to_installed_modpacks(bridge: BridgeClient) -> None:
    _leave_restart(bridge)
    if bridge.state().get("inWorld"):
        bridge.disconnect()
        bridge.wait_until(lambda s: not s.get("inWorld"), timeout=20.0, use_gui=False, desc="left the world")
    for _ in range(4):
        name = bridge.state().get("screenName")
        if name == "InstalledModpacksScreen":
            return
        if name == "JoinMultiplayerScreen":
            bridge.click(Selector(role="button", key="automodpack.packManager.button", enabled=True), timeout=15.0)
            bridge.wait_screen("InstalledModpacksScreen", timeout=30.0)
            return
        if name == "TitleScreen":
            bridge.click(Selector(role="button", key="menu.multiplayer", enabled=True), timeout=15.0)
            bridge.wait_screen("JoinMultiplayerScreen", timeout=30.0)
            continue
        bridge.key(256)
        time.sleep(0.5)
    raise AssertionError(f"could not reach InstalledModpacksScreen from {bridge.state().get('screenName')!r}")


def _open_settings(bridge: BridgeClient) -> None:
    _to_installed_modpacks(bridge)
    bridge.wait_until(lambda g: any("All The Chaos" in t for t in _row_texts(g)), timeout=20.0, desc="installed pack listed")
    bridge.click(Selector(role="other", text="All The Chaos"), timeout=15.0)
    bridge.wait_screen("ModpackSettingsScreen", timeout=30.0)


def _back_to(bridge: BridgeClient, screen: str) -> None:
    bridge.click(Selector(role="button", key="automodpack.back", enabled=True), timeout=15.0)
    bridge.wait_screen(screen, timeout=30.0)


@scenario("atlas-fixtures", description="Atlas: every pure-data screen fixture (prompts, download, world guard) at every size", groups=("atlas",))
def atlas_fixtures(case: TestCase) -> None:
    client = case.client("default")
    try:
        with case.step("boot client"):
            # Real timers, so the skip-verification countdown reads as players see it.
            client.start(fast_timers=False, render=True)
            bridge = client.wait_ready(timeout=float(case.settings["timeouts"]["clientStartSeconds"]))
            bridge.wait_screen("TitleScreen")
            _shoot(bridge, "title", clean=False)
        for fixture in bridge.fixtures():
            with case.step(f"capture {fixture}"):
                before = bridge.state().get("screenRevision")
                bridge.show(fixture)
                bridge.wait_until(lambda s: s.get("screenRevision") != before, timeout=10.0, use_gui=False, desc=f"{fixture} opened")
                _shoot(bridge, fixture.replace(".", "-"))
                if fixture.startswith("browser."):
                    bridge.click(Selector(role="other", text="mods/sodium"), timeout=15.0)
                    _shoot(bridge, fixture.replace(".", "-") + "-selected")
                    _shoot_file_page(bridge)
                    _check_details_follow_selection(bridge)
    finally:
        atlas.collect(client.game_dir, case.target.id)
        client.stop(force=True)


@scenario("atlas-install", description="Atlas: first-install confirm (verified and unverified), review customize, and the install flow", groups=("atlas",))
def atlas_install(case: TestCase) -> None:
    clients = []
    try:
        with case.step("stage a pack with one mod from Modrinth"):
            _stage_pack(case)
            main = case.server.server_dir / "automodpack" / "host-modpack" / "main"
            # A zipped pack, a pack kept as a folder, and a shader with its settings file: two resource packs and one shader.
            for loose in ("resourcepacks/ChaosIcons.zip", "resourcepacks/Winter/pack.mcmeta", "resourcepacks/Winter/pack.png", "shaderpacks/Glow.zip", "shaderpacks/Glow.zip.txt"):
                (main / loose).parent.mkdir(parents=True, exist_ok=True)
                (main / loose).write_text(f"{loose}\n", encoding="utf-8")
            (main / "mods").mkdir(exist_ok=True)
            shutil.copy2(resolve_mod(_LISTED_MOD), main / "mods")
        with case.step("connect and capture the verified first-install confirm and its customize page"):
            client, bridge, fp = _boot_with_server(case)
            clients.append(client)
            _join(case, bridge, fp)
            bridge.wait_screen("PackConfirmScreen", timeout=60.0)
            _shoot(bridge, "pack-confirm-first-install")
            bridge.click(Selector(role="button", key="automodpack.confirm.customize", enabled=True), timeout=15.0)
            bridge.wait_screen("GroupSelectionScreen", timeout=30.0)
            _shoot(bridge, "group-selection-review")
            bridge.key(256)
            bridge.wait_screen("PackConfirmScreen", timeout=30.0)
            bridge.click(Selector(role="button", key="automodpack.back", enabled=True), timeout=15.0)
            bridge.wait_until(lambda s: s.get("screenName") != "PackConfirmScreen", timeout=30.0, use_gui=False, desc="declined")
            client.stop(force=False)

        with case.step("stage unverified jars and local mods, capture the unverified first-install confirm"):
            mods = case.server.server_dir / "automodpack" / "host-modpack" / "main" / "mods"
            for idx in range(1, 9):
                _unverified_jar(mods / f"custom-pack-mod-{idx:02d}.jar", f"pack-{idx}")
            rcon_generate(case)
            fresh = case.client("unverified")
            clients.append(fresh)
            for idx in range(1, 3):
                _unverified_jar(fresh.game_dir / "mods" / f"player-local-mod-{idx}.jar", f"local-{idx}")
            fresh.start(fast_timers=False, render=True)
            bridge = fresh.wait_ready(timeout=float(case.settings["timeouts"]["clientStartSeconds"]))
            _join(case, bridge, fp)
            bridge.wait_screen("PackConfirmScreen", timeout=60.0)
            _shoot(bridge, "pack-confirm-first-install-unverified")

        with case.step("rejoin after undoing the install: the mods moved for this pack come pre-ticked, until there is a new one"):
            moves = Selector(text="you added")
            bridge.click(moves, timeout=15.0)
            _download(bridge)
            assert not (fresh.game_dir / "mods" / "player-local-mod-1.jar").exists(), "the ticked box left the player's mods in place"
            _open_timeline(bridge)
            bridge.click(Selector(role="other", text="All The Chaos installed"), timeout=15.0)
            bridge.click(Selector(role="button", key="automodpack.history.seeChanges", enabled=True), timeout=15.0)
            bridge.wait_screen("ChangeBrowserScreen", timeout=30.0)
            bridge.wait_until(lambda g: select_elements(g, Selector(text="AppleSkin 3.0.10")), timeout=30.0, desc="the mod goes by its name")
            bridge.click(Selector(role="other", text="mods/appleskin"), timeout=15.0)
            bridge.wait_until(lambda g: select_elements(g, Selector(text="squeek502")), timeout=15.0, desc="what the mod says about itself")
            _shoot(bridge, "timeline-files-mod")
            _back_to(bridge, "StateHistoryScreen")
            _restore_and_watch(bridge, "Before All The Chaos")
            assert (fresh.game_dir / "mods" / "player-local-mod-1.jar").exists(), "going back lost the player's mods"
            _leave_restart(bridge)
            _join(case, bridge, fp)
            bridge.wait_screen("PackConfirmScreen", timeout=60.0)
            assert [box["checked"] for box in select_elements(bridge.gui(), moves)] == [True], bridge.gui()
            _shoot(bridge, "pack-confirm-rejoin-unverified")
            bridge.click(Selector(role="button", key="automodpack.back", enabled=True), timeout=15.0)
            bridge.wait_until(lambda s: s.get("screenName") != "PackConfirmScreen", timeout=30.0, use_gui=False, desc="declined")
            _unverified_jar(fresh.game_dir / "mods" / "player-local-mod-3.jar", "local-3")
            _join(case, bridge, fp)
            bridge.wait_screen("PackConfirmScreen", timeout=60.0)
            assert [box["checked"] for box in select_elements(bridge.gui(), moves)] == [False], bridge.gui()
            _shoot(bridge, "pack-confirm-rejoin-new-mod")
    finally:
        for client in clients:
            atlas.collect(client.game_dir, case.target.id)


def _open_timeline(bridge: BridgeClient) -> None:
    _to_installed_modpacks(bridge)
    bridge.click(Selector(role="button", key="automodpack.management.timelineAndStorage", enabled=True), timeout=15.0)
    bridge.wait_screen("StateHistoryScreen", timeout=30.0)
    bridge.wait_until(lambda g: any(_timeline_events(g)), timeout=20.0, desc="timeline loaded")


def _timeline_events(gui: dict) -> list[str]:
    """The timeline's events, newest first, without the day headings."""
    return [text for text in _row_texts(gui) if " | " in text]


def _restore_and_watch(bridge: BridgeClient, row: str) -> list[str]:
    """Goes back to the timeline row titled `row` and returns every screen seen from the confirm to the one after the loading screen."""
    bridge.click(Selector(role="other", text=row), timeout=15.0)
    bridge.click(Selector(role="button", key="automodpack.stateHistory.restore", enabled=True), timeout=15.0)
    bridge.wait_screen("SnapshotRestoreScreen", timeout=30.0)
    bridge.click(Selector(role="button", key="automodpack.stateHistory.restoreConfirm", enabled=True), timeout=15.0)
    seen: list[str] = []

    def settled(state: dict) -> bool:
        name = state.get("screenName")
        if not seen or seen[-1] != name:
            seen.append(name)
        return "DownloadScreen" in seen and name != "DownloadScreen"

    bridge.wait_until(settled, timeout=60.0, poll=0.0, use_gui=False, desc="the restore leaves the loading screen")
    return seen


@scenario("atlas-timeline-restore", description="Atlas: restoring back and forth goes through the loading screen and never duplicates timeline rows", groups=("atlas",))
def atlas_timeline_restore(case: TestCase) -> None:
    client = None
    try:
        with case.step("install the pack"):
            _stage_pack(case)
            # A pack mod makes every restore end on the restart prompt.
            _unverified_jar(case.server.server_dir / "automodpack" / "host-modpack" / "main" / "mods" / "atlas-pack-mod.jar", "restore")
            client, bridge, fp = _boot_with_server(case)
            _install(case, bridge, fp)

        with case.step("go back and forth between the two states: only the marker moves"):
            titles = ["All The Chaos installed", "Before All The Chaos"]
            for turn in range(4):
                _open_timeline(bridge)
                rows = _timeline_events(bridge.gui())
                here = turn % 2
                assert [title in row for title, row in zip(titles, rows, strict=True)] == [True, True], f"turn {turn}: {rows}"
                assert ["You are here" in row for row in rows] == [here == 0, here == 1], f"turn {turn}: {rows}"
                _shoot_once(bridge, f"timeline-turn-{turn}")
                seen = _restore_and_watch(bridge, titles[1 - here])
                assert [name for name in seen if name != "SnapshotRestoreScreen"] == ["DownloadScreen", "Restart"], f"turn {turn}: {seen}"

        with case.step("mods the player adds show up by name, and going back removes them"):
            for mod_id, name in (("atlasjade", "Atlas Jade"), ("atlastweaks", "Atlas Tweaks")):
                _named_mod(client.game_dir / "mods" / f"{mod_id}.jar", mod_id, name)
            _open_timeline(bridge)
            rows = _timeline_events(bridge.gui())
            assert len(rows) == 3 and "You added 2 mods | Atlas Jade, Atlas Tweaks | You are here" in rows[0], rows
            _shoot(bridge, "timeline-own-mods")
            _restore_and_watch(bridge, titles[1])
            assert not (client.game_dir / "mods" / "atlasjade.jar").exists(), "going back kept a mod added later"
            _open_timeline(bridge)
            rows = _timeline_events(bridge.gui())
            assert len(rows) == 3 and "You are here" in rows[2], rows
            _shoot(bridge, "timeline-after-restores")

        with case.step("playing on after going back adds a row on top that says where it started"):
            _named_mod(client.game_dir / "mods" / "atlaszoom.jar", "atlaszoom", "Atlas Zoom")
            _open_timeline(bridge)
            played_on = _timeline_events(bridge.gui())
            assert len(played_on) == 4 and "You added 1 mod | Atlas Zoom · after going back to " in played_on[0], played_on
            assert "You are here" in played_on[0], played_on
            assert [row.split(" | ")[0] for row in played_on[1:]] == [row.split(" | ")[0] for row in rows], played_on
            _shoot(bridge, "timeline-played-on")
    finally:
        if client is not None:
            atlas.collect(client.game_dir, case.target.id)


@scenario("atlas-manage", description="Atlas: management pages, timeline, files, repair, and every update/rollback/deactivate/remove preview", groups=("atlas",))
def atlas_manage(case: TestCase) -> None:
    client = None
    try:
        with case.step("install the pack"):
            _stage_pack(case, editable=MANAGE_EDITABLE)
            keys = case.server.server_dir / "automodpack" / "host-modpack" / "main" / "config" / "main-keys.txt"
            keys.write_text("main-keys\n", encoding="utf-8")
            keys.with_name("main-video.properties").write_text("fov=90\nshadows=high\n", encoding="utf-8")
            client, bridge, fp = _boot_with_server(case)
            _install(case, bridge, fp)

        with case.step("capture the management pages"):
            _to_installed_modpacks(bridge)
            bridge.wait_until(lambda g: any("All The Chaos" in t for t in _row_texts(g)), timeout=20.0, desc="installed pack listed")
            _shoot(bridge, "installed-modpacks")
            bridge.click(Selector(role="button", key="automodpack.management.timelineAndStorage", enabled=True), timeout=15.0)
            bridge.wait_screen("StateHistoryScreen", timeout=30.0)
            bridge.wait_until(lambda g: any(_timeline_events(g)), timeout=20.0, desc="timeline loaded")
            _shoot(bridge, "timeline-and-storage")
            _back_to(bridge, "InstalledModpacksScreen")
            bridge.click(Selector(role="button", key="automodpack.clientSettings.title", enabled=True), timeout=15.0)
            bridge.wait_screen("ClientSettingsScreen", timeout=30.0)
            time.sleep(0.5)
            _shoot(bridge, "client-settings")
            bridge.click(Selector(role="button", key="automodpack.clientSettings.manage", enabled=True), timeout=15.0)
            bridge.wait_screen("PinnedModsScreen", timeout=30.0)
            time.sleep(1.0)
            _shoot(bridge, "pinned-mods")
            _back_to(bridge, "ClientSettingsScreen")
            _back_to(bridge, "InstalledModpacksScreen")
            bridge.click(Selector(role="other", text="All The Chaos"), timeout=15.0)
            bridge.wait_screen("ModpackSettingsScreen", timeout=30.0)
            _shoot(bridge, "modpack-settings-active")
            bridge.click(Selector(role="button", key="automodpack.management.groups", enabled=True), timeout=15.0)
            bridge.wait_screen("GroupSelectionScreen", timeout=30.0)
            _shoot(bridge, "group-selection-settings")
            _check_save_follows_changes(bridge)
            _back_to(bridge, "ModpackSettingsScreen")
            bridge.click(Selector(role="button", key="automodpack.management.history", enabled=True), timeout=15.0)
            bridge.wait_screen("ContentHistoryScreen", timeout=30.0)
            _shoot(bridge, "pack-history")
            bridge.key(256)
            bridge.wait_screen("ModpackSettingsScreen", timeout=30.0)
            bridge.click(Selector(role="button", key="automodpack.management.repair", enabled=True), timeout=15.0)
            bridge.wait_screen("OfflineRepairScreen", timeout=60.0)
            bridge.wait_until(lambda g: select_elements(g, Selector(role="button", key="automodpack.repair.apply")) or None, timeout=60.0, desc="repair inspected")
            _shoot(bridge, "offline-repair")
            bridge.key(256)
            bridge.wait_screen("ModpackSettingsScreen", timeout=30.0)
            bridge.click(Selector(role="button", key="automodpack.management.packFiles", enabled=True), timeout=15.0)
            bridge.wait_screen("ChangeBrowserScreen", timeout=30.0)
            _shoot(bridge, "pack-files")
            bridge.click(Selector(role="button", key="automodpack.management.export", enabled=True), timeout=15.0)
            archive = client.game_dir / "automodpack" / "exports" / "All The Chaos.mrpack"
            bridge.wait_until(lambda _: archive.exists(), timeout=60.0, use_gui=False, desc="pack exported")
            bridge.wait_until(lambda g: any(archive.name in t["description"] for t in g["toasts"]), timeout=10.0, desc="export toast shown")
            # The toast slides out after a few seconds, so one size is all it gets. 1.18.2 draws it after the capture.
            atlas.resize(bridge, 640, 360)
            time.sleep(1.0)
            bridge.screenshot("modpack-exported-toast__640x360")
            with zipfile.ZipFile(archive) as pack:
                index = json.loads(pack.read("modrinth.index.json"))
                assert index["dependencies"]["minecraft"] == case.target.minecraft, index["dependencies"]
                assert pack.read("overrides/config/main-keys.txt") == b"main-keys\n", pack.namelist()
            with zipfile.ZipFile(archive.with_suffix(".zip")) as pack:
                assert json.loads(pack.read("manifest.json"))["minecraft"]["version"] == case.target.minecraft
                assert pack.read("overrides/config/main-keys.txt") == b"main-keys\n", pack.namelist()
            bridge.key(256)
            bridge.wait_screen("ModpackSettingsScreen", timeout=30.0)

        with case.step("publish v2 with a new group and capture the update preview, its files, and the restart prompt"):
            _stage_group_file(case.server.server_dir, "main", "main-content-v2\n")
            overrides = _overrides(editable=MANAGE_EDITABLE)
            overrides["groups"]["sky"] = {"name": "Sky Tweaks", "description": "Brighter sunsets", "category": "extras", "selection": "OPTIONAL"}
            case.configure_server(connection_mode="HOLEPUNCH", overrides=overrides)
            _stage_group_file(case.server.server_dir, "sky", "sky-content\n")
            assert case.server.rcon("automodpack config reload").returncode == 0
            (case.server.server_dir / "automodpack" / "host-modpack" / "patch-notes.md").write_text(PATCH_NOTES, encoding="utf-8")
            rcon_generate(case)
            bridge.click(Selector(role="button", key="automodpack.management.update", enabled=True), timeout=15.0)
            _after_fingerprint(bridge, fp, ("UpdatePreviewScreen",))
            _shoot(bridge, "update-preview")
            _shoot_scrolled(bridge, "update-preview", "All The Chaos 1.4")
            bridge.click(Selector(role="button", key="automodpack.browser.reviewFiles", enabled=True), timeout=15.0)
            bridge.wait_screen("ChangeBrowserScreen", timeout=30.0)
            _shoot(bridge, "update-preview-files")
            bridge.key(256)
            bridge.wait_screen("UpdatePreviewScreen", timeout=30.0)
            bridge.click(Selector(role="button", key="automodpack.update.apply", enabled=True), timeout=15.0)
            bridge.wait_until(
                lambda s: s.get("screenName") in ("Restart", "InstalledModpacksScreen", "ModpackSettingsScreen") or s.get("inWorld"),
                timeout=120.0,
                use_gui=False,
                desc="v2 applies",
            )
            if bridge.state().get("screenName") == "Restart":
                _shoot(bridge, "prompt-restart-update-with-changes")
                _shoot_scrolled(bridge, "prompt-restart-update-with-changes", "All The Chaos 1.4")
                if select_elements(bridge.gui(), Selector(role="button", key="automodpack.changelog.view", enabled=True)):
                    bridge.click(Selector(role="button", key="automodpack.changelog.view", enabled=True), timeout=15.0)
                    bridge.wait_screen("ChangelogScreen", timeout=30.0)
                    _shoot(bridge, "changelog")
                    bridge.key(256)
                    bridge.wait_screen("Restart", timeout=30.0)

        with case.step("capture the timeline, a point's files, and the question before going back to it"):
            _open_timeline(bridge)
            bridge.wait_until(lambda g: sum(1 for t in _row_texts(g) if "All The Chaos" in t) >= 2, timeout=20.0, desc="timeline has the update")
            _shoot(bridge, "timeline")
            point = Selector(role="other", text="All The Chaos installed")
            bridge.click(point, timeout=15.0)
            _shoot(bridge, "timeline-selected")
            bridge.click(Selector(role="button", key="automodpack.stateHistory.restore", enabled=True), timeout=15.0)
            bridge.wait_screen("SnapshotRestoreScreen", timeout=30.0)
            _shoot(bridge, "timeline-restore-preview")
            bridge.click(Selector(role="button", key="automodpack.cancel", enabled=True), timeout=15.0)
            bridge.wait_screen("StateHistoryScreen", timeout=30.0)
            bridge.click(Selector(role="button", key="automodpack.history.seeChanges", enabled=True), timeout=15.0)
            bridge.wait_screen("ChangeBrowserScreen", timeout=30.0)
            bridge.click(Selector(role="other", text="config/main.txt"), timeout=15.0)
            _shoot(bridge, "timeline-files")
            save_copy = Selector(role="button", key="automodpack.browser.saveCopy", enabled=True)
            bridge.click(save_copy, timeout=15.0)
            recovered = client.game_dir / "automodpack" / "recovered"
            bridge.wait_until(lambda g: any(recovered.rglob("main-*.txt")) and bool(select_elements(g, save_copy)), timeout=20.0, desc="save copy wrote the file and freed its button")
            bridge.click(Selector(role="button", text="Filter", enabled=True), timeout=15.0)
            bridge.click(Selector(role="other", text="All files"), timeout=15.0)
            _shoot(bridge, "timeline-files-all")
            _back_to(bridge, "StateHistoryScreen")
            bridge.click(Selector(role="other", text="Before All The Chaos"), timeout=15.0)
            bridge.key(257)
            bridge.wait_screen("ChangeBrowserScreen", timeout=30.0)
            _back_to(bridge, "StateHistoryScreen")

        with case.step("capture the rollback preview from pack history"):
            _open_settings(bridge)
            bridge.click(Selector(role="button", key="automodpack.management.history", enabled=True), timeout=15.0)
            bridge.wait_screen("ContentHistoryScreen", timeout=30.0)
            bridge.wait_until(lambda g: len(_timeline_events(g)) >= 2, timeout=20.0, desc="two pack generations listed")
            _shoot(bridge, "pack-history-two-generations")
            # The version in use starts selected.
            bridge.click(Selector(role="button", key="automodpack.history.seeChanges", enabled=True), timeout=15.0)
            bridge.wait_screen("ChangeBrowserScreen", timeout=30.0)
            _shoot(bridge, "pack-history-entry-notes")
            _shoot_scrolled(bridge, "pack-history-entry-notes", "All The Chaos 1.4")
            _back_to(bridge, "ContentHistoryScreen")
            bridge.click(Selector(role="other", text="You had this"), timeout=15.0)
            # v1's selected files are kept (the timeline says so), so pack history must offer the restore.
            restore = Selector(role="button", key="automodpack.history.restore", enabled=True)
            bridge.wait_until(lambda g: select_elements(g, restore), timeout=15.0, desc="the button follows the selected version")
            _shoot(bridge, "pack-history-selected")
            bridge.click(Selector(role="button", key="automodpack.history.seeChanges", enabled=True), timeout=15.0)
            bridge.wait_screen("ChangeBrowserScreen", timeout=30.0)
            _shoot(bridge, "pack-history-entry")
            bridge.click(Selector(role="button", text="Filter", enabled=True), timeout=15.0)
            bridge.click(Selector(role="other", text="Restore"), timeout=15.0)
            _shoot(bridge, "pack-history-entry-restore-diff")
            assert select_elements(bridge.gui(), restore), "pack history must offer restoring the kept v1 generation"
            bridge.click(restore, timeout=15.0)
            bridge.wait_screen("UpdatePreviewScreen", timeout=60.0)
            _shoot(bridge, "rollback-preview")
            bridge.click(Selector(role="button", key="automodpack.back", enabled=True), timeout=15.0)
            bridge.wait_until(lambda s: s.get("screenName") != "UpdatePreviewScreen", timeout=30.0, use_gui=False, desc="rollback declined")

        with case.step("capture the deactivate and remove previews"):
            _open_settings(bridge)
            bridge.click(Selector(role="button", key="automodpack.management.deactivate", enabled=True), timeout=15.0)
            bridge.wait_screen("UpdatePreviewScreen", timeout=60.0)
            _shoot(bridge, "deactivation-preview")
            _back_to(bridge, "ModpackSettingsScreen")
            bridge.click(Selector(role="button", key="automodpack.management.remove", enabled=True), timeout=15.0)
            bridge.wait_screen("UpdatePreviewScreen", timeout=60.0)
            _shoot(bridge, "removal-preview")
            _back_to(bridge, "ModpackSettingsScreen")

        with case.step("publish an unverified jar and capture the gated update confirm, then the trusted update preview"):
            _unverified_jar(case.server.server_dir / "automodpack" / "host-modpack" / "main" / "mods" / "custom-pack-mod-01.jar", "update")
            (case.server.server_dir / "automodpack" / "host-modpack" / "patch-notes.md").write_text(PATCH_NOTES, encoding="utf-8")
            rcon_generate(case)
            bridge.click(Selector(role="button", key="automodpack.management.update", enabled=True), timeout=15.0)
            _after_fingerprint(bridge, fp, ("PackConfirmScreen", "UpdatePreviewScreen"))
            _shoot(bridge, "pack-confirm-update-unverified")
            _back_to(bridge, "ModpackSettingsScreen")
            bridge.click(Selector(role="button", key="automodpack.management.trustPack", enabled=True), timeout=15.0)
            confirm = Selector(role="button", key="automodpack.management.trustConfirm", enabled=True)
            bridge.wait_until(lambda g: select_elements(g, confirm) or None, timeout=3.0, desc="the button asks for a second click")
            # The question runs out after a few seconds, so one size is all it gets.
            atlas.resize(bridge, *atlas.DEFAULT_SIZE)
            bridge.screenshot("modpack-settings-trust-confirm__640x360")
            bridge.click(Selector(role="button", key="automodpack.management.trustPack", enabled=True), timeout=10.0)
            time.sleep(0.7)
            bridge.click(confirm, timeout=2.0)
            bridge.wait_until(lambda g: select_elements(g, Selector(role="button", key="automodpack.management.untrustPack")) or None, timeout=15.0, desc="pack trusted")
            _shoot(bridge, "modpack-settings-trusted")
            bridge.click(Selector(role="button", key="automodpack.management.update", enabled=True), timeout=15.0)
            _after_fingerprint(bridge, fp, ("UpdatePreviewScreen", "PackConfirmScreen"))
            _shoot(bridge, "update-preview-trusted-unverified")
            _back_to(bridge, "ModpackSettingsScreen")

        with case.step("capture the settings of a pack whose older versions are followed, then ask about them again"):
            heads = next(client.game_dir.parent.rglob("accepted-heads.json"))
            fields = json.loads(heads.read_text(encoding="utf-8"))
            for entry in fields["entries"].values():
                entry["followOlder"] = True
            heads.write_text(json.dumps(fields), encoding="utf-8")
            _open_settings(bridge)
            _shoot(bridge, "modpack-settings-follows-older")
            ask_older = Selector(role="button", key="automodpack.management.askOlder", enabled=True)
            bridge.click(ask_older, timeout=15.0)
            bridge.wait_until(lambda g: not select_elements(g, ask_older), timeout=10.0, desc="the button goes once older versions ask again")
            bridge.wait_until(lambda _: not any(e["followOlder"] for e in json.loads(heads.read_text(encoding="utf-8"))["entries"].values()), timeout=10.0, use_gui=False, desc="the answer is taken back on disk")

        with case.step("capture offline repair with editable changes, findings, and an unowned mod"):
            client.remove_game_file("config/main.txt")
            client.write_game_file("config/main.txt", b"edited locally\n")
            client.remove_game_file("config/main-keys.txt")
            client.write_game_file("config/main-keys.txt", b"edited locally\n")
            client.remove_game_file(MANAGE_MERGED)
            client.write_game_file(MANAGE_MERGED, b"fov=70\nshadows=high\nown=1\n")
            client.remove_game_file("config/complementary.txt")
            client.write_game_file("config/complementary.txt", b"damaged locally\n")
            _unverified_jar(client.game_dir / "mods" / "atlas-player-mod.jar", "unowned")
            _unverified_jar(client.game_dir / "mods" / "atlas-player-mod-2.jar", "unowned-2")
            bridge.click(Selector(role="button", key="automodpack.management.repair", enabled=True), timeout=15.0)
            bridge.wait_screen("OfflineRepairScreen", timeout=60.0)
            bridge.wait_until(lambda g: select_elements(g, Selector(role="button", key="automodpack.repair.apply")) or None, timeout=60.0, desc="repair inspected")
            _shoot(bridge, "offline-repair-findings")
            bridge.click(Selector(text="Keep your changes to 2 config files"), timeout=15.0)
            bridge.click(Selector(text="Keep your changes to pack settings in 1 file"), timeout=15.0)
            _shoot(bridge, "offline-repair-findings-reset")
            bridge.click(Selector(role="button", key="automodpack.repair.chooseFiles", enabled=True), timeout=15.0)
            bridge.wait_screen("KeepListScreen", timeout=15.0)
            bridge.click(Selector(role="other", text="mods/atlas-player-mod.jar"), timeout=15.0)
            _shoot(bridge, "offline-repair-files")
            _back_to(bridge, "OfflineRepairScreen")
            _shoot(bridge, "offline-repair-findings-partial")

        with case.step("Clean up frees what no point needs and keeps every row"):
            _back_to(bridge, "ModpackSettingsScreen")
            _back_to(bridge, "InstalledModpacksScreen")
            client.write_game_file(_object_rel(_LEFTOVER), _LEFTOVER.encode())
            _open_timeline(bridge)
            before = _timeline_events(bridge.gui())
            _shoot(bridge, "timeline-before-clean-up")
            _open_clean_up(bridge)
            _shoot(bridge, "clean-up")
            bridge.click(Selector(role="button", key="automodpack.storage.seeFiles", enabled=True), timeout=15.0)
            bridge.wait_screen("ChangeBrowserScreen", timeout=30.0)
            bridge.click(Selector(role="other", text=hashlib.sha1(_LEFTOVER.encode()).hexdigest()), timeout=15.0)
            _shoot(bridge, "clean-up-files")
            recovered = client.game_dir / "automodpack" / "recovered"
            bridge.click(Selector(role="button", key="automodpack.browser.saveCopy", enabled=True), timeout=15.0)
            bridge.wait_until(lambda _: any(p.is_file() and p.read_bytes() == _LEFTOVER.encode() for p in recovered.rglob("*")), timeout=20.0, desc="a file about to be deleted is saved")
            bridge.wait_until(lambda g: select_elements(g, Selector(role="button", key="automodpack.browser.saveCopy", enabled=True)), timeout=15.0, desc="save copy finished")
            _back_to(bridge, "CleanUpScreen")
            _clean_up(bridge)
            bridge.wait_until(
                lambda g: (
                    not client.game_file_exists(_object_rel(_LEFTOVER))
                    and select_elements(g, Selector(role="button", key="automodpack.storage.cleanupShort", enabled=True))
                    and _timeline_events(g) == before
                ),
                timeout=30.0,
                desc="the leftover file is gone and every row kept",
            )
            _shoot(bridge, "timeline-cleaned-up")

        with case.step("Clean up frees what a deleted instance kept once the player picks it"):
            gone = _missing_instance(client, client.game_dir.parent / "atlas-instance-gone", "only the deleted instance needs this\n")
            away = _missing_instance(client, client.game_dir.parent / "atlas-instance-on-an-unplugged-drive", "only the unplugged instance needs this\n")
            replaced = _missing_instance(client, client.game_dir, "only the instance here before needs this\n")
            _back_to(bridge, "InstalledModpacksScreen")
            _open_timeline(bridge)
            _open_clean_up(bridge)
            _shoot(bridge, "clean-up-missing-instances")
            bridge.click(Selector(role="button", key="automodpack.storage.missingInstances", enabled=True), timeout=15.0)
            bridge.wait_screen("KeepListScreen", timeout=15.0)
            bridge.click(Selector(role="other", text="atlas-instance-gone"), timeout=15.0)
            bridge.click(Selector(role="other", text="An earlier instance in this folder"), timeout=15.0)
            _shoot(bridge, "missing-instances")
            _back_to(bridge, "CleanUpScreen")
            bridge.wait_until(lambda g: select_elements(g, Selector(role="button", key="automodpack.storage.cleanupShort", enabled=True)), timeout=20.0, desc="what goes is measured")
            _shoot(bridge, "clean-up-forgets-instance")
            _clean_up(bridge)
            bridge.wait_until(lambda _: not client.game_file_exists(gone) and not client.game_file_exists(replaced), timeout=30.0, desc="the files of the deleted and the replaced instance are gone")
            assert client.game_file_exists(away), "a missing instance the player kept lost its file"
            bridge.wait_until(lambda g: select_elements(g, Selector(role="button", key="automodpack.storage.cleanupShort", enabled=True)), timeout=30.0, desc="the timeline is back")

        with case.step("Clean up can also delete the rows below the selected one"):
            assert len(before) > 3, before
            _open_clean_up(bridge)
            assert not select_elements(bridge.gui(), Selector(role="button", key="automodpack.storage.cleanupShort", enabled=True)), "there is still something to free after a clean up"
            bridge.click(Selector(role="button", key="automodpack.cancel", enabled=True), timeout=15.0)
            bridge.wait_screen("StateHistoryScreen", timeout=30.0)
            _open_clean_up(bridge, older_than=before[1].split(" | ")[0])
            _shoot(bridge, "clean-up-older")
            _clean_up(bridge)
            bridge.wait_until(
                lambda g: [row.split(" | ")[0] for row in _timeline_events(g)] == [row.split(" | ")[0] for row in before[:2]],
                timeout=30.0,
                desc="only the selected row and the one above it left",
            )
            _shoot(bridge, "timeline-forgot-older")
    finally:
        if client is not None:
            atlas.collect(client.game_dir, case.target.id)


@scenario("atlas-launch-update", description="Atlas: the toasts for a pack updated while starting, a pack with nothing to choose, and a new optional group", groups=("atlas",))
def atlas_launch_update(case: TestCase) -> None:
    client = None
    try:
        with case.step("install the pack"):
            overrides = _overrides()
            overrides["categories"] = {}
            overrides["groups"] = {"main": overrides["groups"]["main"]}
            case.configure_server(connection_mode="HOLEPUNCH", overrides=overrides)
            _stage_group_file(case.server.server_dir, "main", "main-content\n")
            client, bridge, fp = _boot_with_server(case)
            _install(case, bridge, fp)
            client.stop(force=False)

        with case.step("capture the launch update toast"):
            _stage_group_file(case.server.server_dir, "main", "main-content-v2\n")
            rcon_generate(case)
            # The pinned address trusted one session only; the launch sync needs a saved pin.
            origin = f"{case.server.host}:{case.server.game_port}"
            client.write_game_file("automodpack/automodpack-bootstrap.json", json.dumps({"origin": origin, "fingerprint": fp}).encode())
            client.start(fast_timers=case.fast_timers, render=True)
            bridge = client.wait_ready(timeout=float(case.settings["timeouts"]["clientStartSeconds"]))
            bridge.wait_until(lambda g: any(t["title"] == "Modpack updated" for t in g["toasts"]), timeout=10.0, desc="launch update toast shown")
            time.sleep(0.35)
            # The toast slides out after a few seconds, so one size is all it gets.
            atlas.resize(bridge, *atlas.DEFAULT_SIZE)
            bridge.screenshot("title-launch-update-toast__640x360")

        with case.step("capture the settings of a pack with nothing to choose"):
            _open_settings(bridge)
            _shoot(bridge, "modpack-settings-one-group")
            bridge.click(Selector(role="button", key="automodpack.management.groups", enabled=True), timeout=15.0)
            bridge.wait_screen("GroupSelectionScreen", timeout=30.0)
            _shoot(bridge, "group-selection-one-group")
            client.stop(force=False)

        with case.step("capture the toast and the badge of an optional group a launch update brought"):
            overrides["groups"]["zoom"] = {"name": "Zoomify", "description": "Smooth spyglass zoom", "selection": "OPTIONAL"}
            case.configure_server(connection_mode="HOLEPUNCH", overrides=overrides)
            _stage_group_file(case.server.server_dir, "main", "main-content-v3\n")
            _stage_group_file(case.server.server_dir, "zoom", "zoom-content\n")
            assert case.server.rcon("automodpack config reload").returncode == 0
            rcon_generate(case)
            client.start(fast_timers=case.fast_timers, render=True)
            bridge = client.wait_ready(timeout=float(case.settings["timeouts"]["clientStartSeconds"]))
            bridge.wait_until(lambda g: any(t["title"] == "Modpack updated" for t in g["toasts"]), timeout=10.0, desc="launch update toast shown")
            time.sleep(0.35)
            atlas.resize(bridge, *atlas.DEFAULT_SIZE)
            bridge.screenshot("title-launch-update-new-group-toast__640x360")
            _open_settings(bridge)
            _shoot(bridge, "modpack-settings-new-group")
            groups = Selector(role="button", key="automodpack.management.groups", enabled=True)
            marked_groups = Selector(role="button", text="Pack groups New", enabled=True)
            assert select_elements(bridge.gui(), marked_groups), "the way to the groups must say that one is new"
            zoom_is_new = lambda g: any(t.startswith("Zoomify New") for t in _row_texts(g))
            bridge.click(marked_groups, timeout=15.0)
            bridge.wait_screen("GroupSelectionScreen", timeout=30.0)
            bridge.wait_until(zoom_is_new, timeout=5.0, desc="the new group is marked")
            _shoot(bridge, "group-selection-new-group")
            bridge.click(Selector(role="other", text="Zoomify"), timeout=10.0)
            bridge.wait_until(lambda g: not zoom_is_new(g), timeout=5.0, desc="a group the player has looked at is no longer new")
            _back_to(bridge, "ModpackSettingsScreen")
            _back_to(bridge, "InstalledModpacksScreen")
            bridge.click(Selector(role="other", text="All The Chaos"), timeout=15.0)
            bridge.wait_screen("ModpackSettingsScreen", timeout=30.0)
            assert not select_elements(bridge.gui(), marked_groups), "nothing is new any more"
            bridge.click(groups, timeout=15.0)
            bridge.wait_screen("GroupSelectionScreen", timeout=30.0)
            assert not zoom_is_new(bridge.gui()), "a group the player has looked at stays seen"
            atlas.collect(client.game_dir, case.target.id)
            client.stop(force=False)

        with case.step("capture a pack whose install could not finish at launch"):
            jar = case.server.server_dir / "automodpack" / "host-modpack" / "main" / "mods" / "custom-pack-mod-01.jar"
            _unverified_jar(jar, "waiting")
            rcon_generate(case)
            client = case.client("waiting")
            _write_install_bootstrap(case, client)
            sha1 = hashlib.sha1(jar.read_bytes()).hexdigest()
            (case.server.server_dir / "automodpack" / "server" / "data" / "objects" / sha1[:2] / sha1[2:]).unlink()
            jar.unlink()
            client.start(fast_timers=case.fast_timers, render=True)
            bridge = client.wait_ready(timeout=float(case.settings["timeouts"]["clientStartSeconds"]))
            _open_settings(bridge)
            shown = [key for key in ("finishInstall", "packFiles", "remove", "history", "groups", "trustPack", "repair", "stopSyncing", "deactivate") if select_elements(bridge.gui(), Selector(role="button", key=f"automodpack.management.{key}"))]
            assert shown == ["finishInstall", "packFiles", "remove"], shown
            _shoot(bridge, "modpack-settings-waiting")

        with case.step("remove the server's pin with a second click"):
            _back_to(bridge, "InstalledModpacksScreen")
            bridge.click(Selector(role="button", key="automodpack.back", enabled=True), timeout=15.0)
            bridge.wait_screen("JoinMultiplayerScreen", timeout=15.0)
            _shoot(bridge, "multiplayer", clean=False)
            edit = Selector(role="button", text="Edit", enabled=True)
            # The bridge sees no rows in Minecraft's own list, so this clicks where the only server is.
            gui = bridge.gui()
            bridge.call("click", x=gui["screenWidth"] // 2, y=50, screenRevision=gui["screenRevision"])
            bridge.click(edit, timeout=5.0)
            pinned = Selector(role="button", key="automodpack.pin.active", enabled=True)
            confirm = Selector(role="button", key="automodpack.pin.removeConfirm", enabled=True)
            bridge.click(pinned, timeout=15.0)
            bridge.wait_until(lambda g: select_elements(g, confirm) or None, timeout=3.0, desc="the button asks for a second click")
            bridge.click(pinned, timeout=10.0)
            time.sleep(0.7)
            bridge.click(confirm, timeout=2.0)
            bridge.wait_until(lambda g: select_elements(g, Selector(role="button", key="automodpack.pin.removed")) or None, timeout=3.0, desc="pin removed")
            client.stop(force=False)
    finally:
        if client is not None:
            atlas.collect(client.game_dir, case.target.id)


@scenario("atlas-version-switch", description="Atlas: preload version-mismatch toast and the manual and automatic version-switch previews", groups=("atlas",))
def atlas_version_switch(case: TestCase) -> None:
    client = None
    try:
        with case.step("install the pack"):
            _stage_pack(case)
            client, bridge, fp = _boot_with_server(case)
            _install(case, bridge, fp)
            client.stop(force=False)
            case.server.stop(force=False)

        with case.step("capture the preload mismatch toast and the inactive pack page"):
            _rewrite_installed_mc_version(client.game_dir, case.target, deactivate=False)
            client.start(fast_timers=case.fast_timers, render=True)
            bridge = client.wait_ready(timeout=float(case.settings["timeouts"]["clientStartSeconds"]))
            bridge.wait_screen("TitleScreen")
            assert "skipping launch sync and modpack load" in client.game_log() or "skipping modpack load" in client.game_log(), (
                "expected preload version gate to skip incompatible active pack"
            )
            time.sleep(0.35)
            # The toast slides out after a few seconds, so one size is all it gets.
            atlas.resize(bridge, *atlas.DEFAULT_SIZE)
            bridge.screenshot("title-version-mismatch-toast__640x360")
            client.stop(force=False)

        with case.step("activate without launcher metadata: manual switch preview"):
            _rewrite_installed_mc_version(client.game_dir, case.target, deactivate=True)
            client.start(fast_timers=case.fast_timers, render=True)
            bridge = client.wait_ready(timeout=float(case.settings["timeouts"]["clientStartSeconds"]))
            _open_settings(bridge)
            _shoot(bridge, "modpack-settings-inactive")
            bridge.click(Selector(role="button", key="automodpack.management.activate", enabled=True), timeout=15.0)
            bridge.wait_screen("UpdatePreviewScreen", timeout=30.0)
            _shoot(bridge, "activate-manual-version-switch")
            _back_to(bridge, "ModpackSettingsScreen")

        with case.step("activate with Prism metadata: automatic switch preview"):
            (client.game_dir.parent / "mmc-pack.json").write_text(
                json.dumps({"formatVersion": 1, "components": [{"uid": "net.minecraft", "version": case.target.minecraft}, {"uid": "net.fabricmc.fabric-loader", "version": "0.16.10"}]}),
                encoding="utf-8",
            )
            bridge.click(Selector(role="button", key="automodpack.management.activate", enabled=True), timeout=15.0)
            bridge.wait_screen("UpdatePreviewScreen", timeout=30.0)
            _shoot(bridge, "activate-auto-version-switch")
    finally:
        if client is not None:
            atlas.collect(client.game_dir, case.target.id)


@scenario("atlas-world", description="Atlas: LAN screen with the Modpack sharing button and the server screen in a singleplayer world", groups=("atlas",))
def atlas_world(case: TestCase) -> None:
    client = case.client("default")
    client.write_game_file("automodpack/host-modpack/main/config/atlas.txt", b"published by the atlas\n")
    try:
        with case.step("boot client and create a world"):
            client.start(fast_timers=case.fast_timers, render=True)
            bridge = client.wait_ready(timeout=float(case.settings["timeouts"]["clientStartSeconds"]))
            bridge.wait_screen("TitleScreen")
            create_singleplayer_world(bridge)

        with case.step("capture the LAN and server screens"):
            bridge.pause()
            _click_first(bridge, ("Open to LAN", "Multiplayer Options", "World Options"))
            bridge.wait_until(lambda g: select_elements(g, Selector(role="button", text="Modpack sharing")) or None, desc="Modpack sharing button")
            _shoot(bridge, "lan-screen", clean=False)
            bridge.click(Selector(role="button", text="Modpack sharing"))
            bridge.wait_screen("ServerScreen")
            bridge.wait_until(lambda g: select_elements(g, Selector(role="button", key="automodpack.server.publishConfirm", enabled=True)) or None, timeout=60.0, desc="the world's pack")
            _shoot(bridge, "server-world")
            bridge.click(Selector(role="button", key="automodpack.management.shareOn", enabled=True))
            bridge.wait_until(lambda g: select_elements(g, Selector(role="button", key="automodpack.management.shareOff", enabled=True)) or None, timeout=60.0, desc="sharing the generated pack is off")
            _shoot(bridge, "server-world-off")
            bridge.click(Selector(role="button", key="automodpack.management.shareOff", enabled=True))
            bridge.wait_until(lambda g: select_elements(g, Selector(role="button", key="automodpack.server.publishConfirm", enabled=True)) or None, timeout=60.0, desc="sharing the generated pack is back on")
            client.write_game_file("automodpack/host-modpack/main/config/atlas.txt", b"changed by the atlas\n")
            publish_from_screen(bridge, client.game_dir, notes="Changed from the atlas", capture=lambda screen: _shoot(bridge, f"server-world-{screen}"))

        with case.step("the owner opens the same screen with the command, without cheats"):
            bridge.key(256)
            _leave_to_world(bridge)
            open_server_screen(bridge)
            _shoot(bridge, "server-world-command")
            _open_server_groups(bridge)
            _shoot(bridge, "server-world-groups")
            bridge.click(Selector(role="button", key="automodpack.back"))
            bridge.click(Selector(role="button", key="automodpack.server.restart", enabled=True))
            bridge.wait_until(lambda g: select_elements(g, Selector(role="button", key="automodpack.server.restart", enabled=True)) or None, timeout=60.0, desc="hosting restarted")

        with case.step("open the world to LAN from the screen and come back to the invite"):
            bridge.allow_offline_lan()
            bridge.click(Selector(role="button", text="Open to LAN", enabled=True))
            _open_world_to_lan(bridge)
            bridge.wait_screen("ServerScreen", timeout=30.0)
            bridge.click(Selector(role="button", key="automodpack.server.copyInvite", enabled=True), timeout=30.0)
            _shoot(bridge, "server-world-open")
            assert "#amp2=" in bridge.clipboard()
    finally:
        atlas.collect(client.game_dir, case.target.id)
        client.stop(force=True)


def _open_server_history(bridge: BridgeClient) -> None:
    bridge.click(Selector(role="button", key="automodpack.server.history", enabled=True), timeout=60.0)
    bridge.wait_screen("ServerHistoryScreen")
    bridge.wait_until(lambda g: select_elements(g, Selector(role="other", text="#1 ")) or None, timeout=30.0, desc="the published versions")


def _open_server_groups(bridge: BridgeClient) -> None:
    bridge.click(Selector(role="button", key="automodpack.server.groups", enabled=True), timeout=60.0)
    bridge.wait_screen("ServerGroupsScreen")
    bridge.wait_until(lambda g: select_elements(g, Selector(role="button", key="automodpack.browser.view.allFiles", enabled=True)) or None, timeout=30.0, desc="the server's groups")


def _reopen_server_groups(bridge: BridgeClient) -> None:
    bridge.click(Selector(role="button", key="automodpack.back"))
    bridge.wait_screen("ServerScreen")
    _open_server_groups(bridge)


def _open_world_to_lan(bridge: BridgeClient) -> None:
    """Presses the vanilla LAN screen's own controls; since 26.2 LAN is a switch, which the bridge does not count as a button."""
    start, switch = Selector(role="button", text="Start LAN World"), Selector(role="other", text="LAN: OFF")
    lan = bridge.wait_until(lambda g: next((sel for sel in (start, switch) if select_elements(g, sel)), None), desc="the LAN screen")
    bridge.click(lan)
    if lan is switch:
        bridge.click(Selector(role="button", text="Apply Changes", enabled=True))


def _leave_to_world(bridge: BridgeClient) -> None:
    """Closes whatever screens are open over the world; opening to LAN closes them by itself on some versions."""
    deadline = time.monotonic() + 30.0
    while bridge.state().get("screenName") is not None:
        assert time.monotonic() < deadline, f"still on {bridge.state().get('screenName')}"
        bridge.key(256)
        time.sleep(0.5)


@scenario("atlas-server", description="Atlas: an operator runs a dedicated server's pack from the server screen: publish, history, revert, notes, cleanup, groups, stop, start, and nothing after losing op", groups=("atlas",))
def atlas_server(case: TestCase) -> None:
    _stage_pack(case)
    client = None
    try:
        with case.step("install the pack and join as a plain player"):
            client, bridge, fp = _boot_with_server(case)
            _install(case, bridge, fp)
            client.stop(force=False)
            client.start(fast_timers=case.fast_timers, render=True)
            bridge = client.wait_ready(timeout=float(case.settings["timeouts"]["clientStartSeconds"]))
            _join(case, bridge, fp)
            wait_until_in_world(bridge)

        server_dir = case.server.server_dir
        player, _ = offline_identity(client.name)
        with case.step("without operator rights the command answers in chat"):
            seen = len(client.game_log())
            run_command(bridge, "/automodpack")
            bridge.wait_until(lambda s: "[CHAT] AutoModpack" in client.game_log()[seen:] or None, timeout=20.0, use_gui=False, desc="the chat answer")
            assert bridge.state().get("screenName") is None, "a plain player must not get the server screen"

        with case.step("an operator gets the screen, publishes and goes back to the first version"):
            assert case.server.rcon(f"op {player}").returncode == 0
            open_server_screen(bridge)
            _shoot(bridge, "server")
            first = host_content_token(server_dir)
            _stage_group_file(server_dir, GROUP_IDS[0], "changed from the atlas\n")
            publish_from_screen(bridge, server_dir, notes="Changed from the atlas", capture=lambda screen: _shoot(bridge, f"server-{screen}"))
            _shoot(bridge, "server-published")
            _open_server_history(bridge)
            _shoot(bridge, "server-history")
            bridge.click(Selector(role="other", text="#1 "))
            bridge.key(257)
            bridge.wait_screen("ChangeBrowserScreen", timeout=30.0)
            _shoot(bridge, "server-history-entry")
            bridge.click(Selector(role="button", key="automodpack.history.restore", enabled=True))
            bridge.wait_screen("ServerPublishScreen")
            use = Selector(role="button", key="automodpack.history.restore", enabled=True)
            bridge.wait_until(lambda g: select_elements(g, use) or None, timeout=60.0, desc="what going back changes")
            _shoot(bridge, "server-revert")
            bridge.click(use)
            bridge.wait_screen("ServerScreen")
            bridge.wait_until(lambda s: host_content_token(server_dir) == first or None, timeout=120.0, use_gui=False, desc="the first version is current again")

        with case.step("rewrite the current version's notes"):
            _open_server_history(bridge)
            bridge.click(Selector(role="other", text="#3 "))
            bridge.click(Selector(role="button", key="automodpack.history.seeChanges", enabled=True), timeout=15.0)
            bridge.click(Selector(role="button", key="automodpack.server.editNotes", enabled=True), timeout=30.0)
            bridge.wait_screen("ServerNotesScreen")
            bridge.type_text(Selector(role="textfield"), "Corrected from the atlas")
            _shoot(bridge, "server-notes")
            bridge.click(Selector(role="button", key="automodpack.selection.save", enabled=True))
            bridge.wait_screen("ServerScreen")
            _open_server_history(bridge)
            corrected = Selector(role="other", text="Corrected from the atlas")
            bridge.wait_until(lambda g: select_elements(g, corrected) or None, timeout=30.0, desc="the corrected notes")

        with case.step("delete the files of old versions"):
            bridge.click(Selector(role="button", key="automodpack.server.storage", enabled=True))
            bridge.wait_screen("ServerStorageScreen")
            clean = Selector(role="button", key="automodpack.storage.cleanupShort", enabled=True)
            bridge.wait_until(lambda g: select_elements(g, clean) or None, timeout=30.0, desc="what a cleanup frees")
            _shoot(bridge, "server-storage")
            bridge.click(clean)
            bridge.wait_screen("ServerScreen")
            _open_server_history(bridge)
            gone = Selector(role="other", text="Files gone")
            bridge.wait_until(lambda g: select_elements(g, gone) or None, timeout=30.0, desc="an old version without its files")
            _shoot(bridge, "server-history-cleaned")
            bridge.click(Selector(role="button", key="automodpack.back"))
            bridge.wait_screen("ServerScreen")

        with case.step("look at the groups, import a new folder and reload the config"):
            server_config = server_dir / "automodpack" / "server.toml"
            _open_server_groups(bridge)
            _shoot(bridge, "server-groups")
            _stage_group_file(server_dir, "tweaks", "a folder no group names yet\n")
            _reopen_server_groups(bridge)
            _shoot(bridge, "server-groups-new-folder")
            bridge.click(Selector(role="other", text="tweaks"))
            bridge.wait_until(lambda s: "tweaks" in server_config.read_text(encoding="utf-8") or None, timeout=30.0, use_gui=False, desc="the import must reach server.toml")
            bridge.wait_until(lambda g: select_elements(g, Selector(role="other", text="tweaks")) or None, timeout=30.0, desc="the imported group")
            _shoot(bridge, "server-groups-imported")
            bridge.click(Selector(role="other", text="tweaks"), timeout=30.0)
            bridge.wait_screen("ChangeBrowserScreen", timeout=30.0)
            _shoot(bridge, "server-group")
            bridge.click(Selector(role="button", key="automodpack.back"))
            bridge.wait_screen("ServerGroupsScreen")
            bridge.click(Selector(role="button", key="automodpack.browser.view.allFiles", enabled=True))
            bridge.wait_screen("ChangeBrowserScreen", timeout=30.0)
            _shoot(bridge, "server-all-files")
            bridge.click(Selector(role="button", key="automodpack.back"))
            bridge.wait_screen("ServerGroupsScreen")
            bridge.click(Selector(role="button", key="automodpack.back"))
            bridge.wait_screen("ServerScreen")
            reload = Selector(role="button", key="automodpack.server.reload", enabled=True)
            bridge.click(reload)
            bridge.wait_until(lambda g: select_elements(g, reload) or None, timeout=30.0, desc="the config is read again")

        with case.step("copy the DNS record"):
            bridge.type_text(Selector(role="textfield"), "play.example.com")
            bridge.click(Selector(role="button", key="automodpack.server.copyDns", enabled=True))
            _shoot(bridge, "server-dns")
            record = bridge.clipboard()
            assert "play.example.com" in record and "TXT" in record, f"not a DNS record: {record!r}"

        with case.step("stop and start hosting"):
            bridge.click(Selector(role="button", key="automodpack.server.stop", enabled=True), timeout=30.0)
            start = Selector(role="button", key="automodpack.server.start", enabled=True)
            bridge.wait_until(lambda g: select_elements(g, start) or None, timeout=60.0, desc="hosting stopped")
            _shoot(bridge, "server-stopped")
            bridge.click(start)
            bridge.wait_until(lambda g: select_elements(g, Selector(role="button", key="automodpack.server.stop", enabled=True)) or None, timeout=60.0, desc="hosting started")

        with case.step("losing operator rights with the publish dialog open changes nothing"):
            _stage_group_file(server_dir, GROUP_IDS[0], "must not be published\n")
            bridge.click(Selector(role="button", key="automodpack.server.publishConfirm", enabled=True))
            confirm = Selector(role="button", key="automodpack.server.publishConfirm", enabled=True)
            bridge.wait_until(lambda g: select_elements(g, confirm) or None, timeout=60.0, desc="the preview of the next version")
            assert case.server.rcon(f"deop {player}").returncode == 0
            bridge.click(confirm)
            bridge.wait_until(lambda g: select_elements(g, Selector(text="You can no longer manage this server.")) or None, timeout=30.0, desc="the refusal")
            _shoot(bridge, "server-denied")
            assert host_content_token(server_dir) == first, "a player without operator rights published a version"
    finally:
        if client is not None:
            atlas.collect(client.game_dir, case.target.id)
            client.stop(force=True)


def _download_as(case: TestCase, name: str, objects: list[str], *, pace: float = 0.0) -> None:
    """Downloads like the player {name} would, with a host secret of their own; {pace} waits between the chunks."""
    secrets = case.server.server_dir / "automodpack" / "credentials" / "secrets.json"
    issued = json.loads(secrets.read_text(encoding="utf-8"))
    secret = f"atlas-{name}"
    key = hashlib.sha256(secret.encode()).hexdigest()
    if key not in issued["secrets"]:
        issued["secrets"][key] = {"playerId": offline_identity(name)[1], "timestamp": int(time.time()), "name": name}
        secrets.write_text(json.dumps(issued), encoding="utf-8")
    # The host's certificate signs itself, and this stand-in has nothing to protect.
    trusting = ssl._create_unverified_context()

    def fetch(target: str) -> None:
        request = urllib.request.Request(f"https://{case.server.host}:{case.server.endpoint_port}/{target}", headers={"Authorization": f"Bearer {secret}"})
        with urllib.request.urlopen(request, timeout=30, context=trusting) as response:
            while response.read(1 << 20):
                time.sleep(pace)

    # The host reads new secrets about once a second.
    deadline = time.monotonic() + 15.0
    while True:
        try:
            fetch("head")
            break
        except urllib.error.HTTPError as refused:
            if refused.code != 401 or time.monotonic() > deadline:
                raise
            time.sleep(0.5)
    for sha1 in objects:
        fetch(f"objects/{sha1}")


@scenario("server-activity", description="Several players download from a server while its operator watches the hosting screen", groups=("atlas",))
def server_activity(case: TestCase) -> None:
    case.configure_server(connection_mode="HTTP", overrides=_overrides())
    _stage_group_file(case.server.server_dir, "main", "main-content\n")
    case.stage_server_file("automodpack/host-modpack/main/config/big.bin", random.Random(1).randbytes(48 << 20))
    client = None
    try:
        with case.step("install the pack and open the screen as an operator"):
            client, bridge, fp = _boot_with_server(case)
            _install(case, bridge, fp)
            client.stop(force=False)
            client.start(fast_timers=case.fast_timers, render=True)
            bridge = client.wait_ready(timeout=float(case.settings["timeouts"]["clientStartSeconds"]))
            _join(case, bridge, fp)
            wait_until_in_world(bridge)
            assert case.server.rcon(f"op {offline_identity(client.name)[0]}").returncode == 0
            open_server_screen(bridge)

        content = case.server.server_dir / "automodpack" / "host-modpack" / "main" / "config" / "big.bin"
        objects = [hashlib.sha1(content.read_bytes()).hexdigest()]
        with case.step("a player who only checked is behind after the next version"):
            _download_as(case, "okapi", [])
            _stage_group_file(case.server.server_dir, "main", "main-content-v2\n")
            rcon_generate(case)
            bridge.wait_until(lambda g: any(row.startswith("okapi | Not updated yet") for row in _row_texts(g)) or None, timeout=15.0, desc="the player who has not come back")

        with case.step("players who download are on the page while it happens and after"):
            _download_as(case, "mira", objects)
            running = threading.Thread(target=_download_as, args=(case, "Fenn", objects), kwargs={"pace": 0.5}, daemon=True)
            running.start()
            bridge.wait_until(lambda g: any(row.startswith("Fenn | Downloading") and "big.bin" in row for row in _row_texts(g)) or None, timeout=30.0, desc="the running download")
            _shoot(bridge, "server-activity-running")
            running.join(timeout=90.0)
            assert not running.is_alive(), "the paced download never ended"
            bridge.wait_until(lambda g: not any("Downloading" in row for row in _row_texts(g)) or None, timeout=15.0, desc="no download left")
            rows = _row_texts(bridge.gui())
            assert sum("Downloaded 48.0 MiB" in row and row.startswith(("mira", "Fenn")) for row in rows) == 2, rows

        with case.step("the last day reaches further back"):
            bridge.click(Selector(role="button", key="automodpack.server.lastHalfHour", enabled=True))
            bridge.wait_until(lambda g: select_elements(g, Selector(role="button", key="automodpack.server.lastDay", enabled=True)) or None, desc="the last day")
            _shoot(bridge, "server-activity-day")
    finally:
        if client is not None:
            atlas.collect(client.game_dir, case.target.id)
            client.stop(force=True)


def _share_installed(case: TestCase, host) -> BridgeClient:
    """Installs the pack, stops its server, opens a world and turns sharing on; leaves the sharing screen open."""
    with case.step("install the pack from a server, then stop that server"):
        case.server.start()
        host.start(fast_timers=case.fast_timers, render=True)
        case.server.wait_ready(timeout=float(case.settings["timeouts"]["serverStartSeconds"]))
        fp = wait_for_tls_fingerprint(case, timeout=60.0)
        bridge = host.wait_ready(timeout=float(case.settings["timeouts"]["clientStartSeconds"]))
        _install(case, bridge, fp)
        _to_installed_modpacks(bridge)
        case.server.stop()
        _back_to(bridge, "JoinMultiplayerScreen")
        bridge.key(256)
        bridge.wait_screen("TitleScreen")
    with case.step("open a world and share the installed pack"):
        create_singleplayer_world(bridge)
        bridge.allow_offline_lan()
        bridge.pause()
        _click_first(bridge, ("Open to LAN", "World Options"))
        bridge.click(Selector(role="button", text="Modpack sharing"))
        bridge.wait_screen("ServerScreen")
        share = Selector(role="button", key="automodpack.management.shareOff", enabled=True)
        bridge.wait_until(lambda g: select_elements(g, share) or None, timeout=60.0, desc="an installed pack starts unshared")
        _shoot(bridge, "server-installed-off")
        bridge.click(share)
        bridge.wait_until(lambda g: select_elements(g, Selector(role="button", key="automodpack.management.shareOn", enabled=True)) or None, timeout=60.0, desc="sharing is switched on")
    return bridge


@scenario("atlas-share-installed", description="Atlas: a player shares the installed pack from a LAN world and a second player installs it with the copied invite", groups=("atlas",))
def atlas_share_installed(case: TestCase) -> None:
    # The host never picked the optional groups, so its world must offer the pack without them.
    _stage_pack(case)
    host = case.client("default")
    joiner = None
    try:
        bridge = _share_installed(case, host)

        with case.step("open the world to LAN and copy the invite"):
            bridge.click(Selector(role="button", key="automodpack.back"))
            _open_world_to_lan(bridge)
            _leave_to_world(bridge)
            open_server_screen(bridge)
            bridge.click(Selector(role="button", key="automodpack.server.copyInvite", enabled=True), timeout=60.0)
            _shoot(bridge, "server-installed-on")
            invite = bridge.clipboard()
            assert "#amp2=" in invite and ":" in invite, f"the invite must hold the address and fingerprint: {invite!r}"

        with case.step("a second player joins with the invite and installs the same pack"):
            joiner = case.client("joiner")
            joiner.start(fast_timers=case.fast_timers, render=True)
            guest = joiner.wait_ready(timeout=float(case.settings["timeouts"]["clientStartSeconds"]))
            guest.connect(invite)
            guest.wait_screen("PackConfirmScreen", timeout=90.0)
            guest.screenshot("joiner-confirm")
            guest.click(Selector(role="button", key="automodpack.firstConnect.download", enabled=True), timeout=30.0)
            gid = GROUP_IDS[0]
            guest.wait_until(lambda s: _has_pack_file(joiner.game_dir, f"{gid}-content") or None, timeout=120.0, use_gui=False, desc="the shared pack's files reach the second player")
            assert not _has_pack_file(joiner.game_dir, "bsl-content"), "a group the host does not hold must not be offered"
    finally:
        for client in (host, joiner):
            if client is not None:
                atlas.collect(client.game_dir, case.target.id)
                client.stop(force=True)


def _has_pack_file(game_dir: Path, content: str) -> bool:
    return any(p.is_file() and p.stat().st_size < 4096 and content in p.read_text(errors="ignore") for p in (game_dir / "config").rglob("*"))


@scenario("atlas-local-conflict", description="Atlas: preload local-conflict toast and update preview naming conflicting local mods", groups=("atlas",))
def atlas_local_conflict(case: TestCase) -> None:
    client = None
    try:
        with case.step("install a pack with a pack mod"):
            overrides = _overrides()
            overrides["categories"] = {}
            overrides["groups"] = {"main": overrides["groups"]["main"]}
            case.configure_server(connection_mode="HOLEPUNCH", overrides=overrides)
            _stage_group_file(case.server.server_dir, "main", "main-content\n")
            _named_mod(case.server.server_dir / "automodpack" / "host-modpack" / "main" / "mods" / "pack-conflict-2.0.jar", "conflict_demo", "Conflict Demo", "2.0.0")
            client, bridge, fp = _boot_with_server(case)
            _install(case, bridge, fp)
            client.stop(force=False)

        with case.step("add a colliding local mod and boot offline to capture the preload toast"):
            _named_mod(client.game_dir / "mods" / "local-conflict-1.0.jar", "conflict_demo", "Conflict Demo", "1.0.0")
            client_toml = client.game_dir / "automodpack" / "client.toml"
            text = client_toml.read_text(encoding="utf-8") if client_toml.exists() else ""
            if "update-selected-modpack-on-launch" in text:
                text = "\n".join(
                    "update-selected-modpack-on-launch = false" if line.strip().startswith("update-selected-modpack-on-launch") else line
                    for line in text.splitlines()
                ) + "\n"
            else:
                text = text + ("\n" if text and not text.endswith("\n") else "") + "update-selected-modpack-on-launch = false\n"
            client_toml.write_text(text, encoding="utf-8")
            client.start(fast_timers=case.fast_timers, render=True)
            bridge = client.wait_ready(timeout=float(case.settings["timeouts"]["clientStartSeconds"]))
            bridge.wait_until(lambda g: any("Local mod shadowed pack mod" in t["title"] for t in g["toasts"]), timeout=15.0, desc="local conflict toast shown")
            time.sleep(1.0)
            atlas.resize(bridge, *atlas.DEFAULT_SIZE)
            bridge.screenshot("title-local-conflict-toast__640x360")

        with case.step("publish v2 and open the update preview naming the conflicting local mod"):
            _stage_group_file(case.server.server_dir, "main", "main-content-v2\n")
            rcon_generate(case)
            _open_settings(bridge)
            bridge.click(Selector(role="button", key="automodpack.management.update", enabled=True), timeout=15.0)
            _after_fingerprint(bridge, fp, ("UpdatePreviewScreen",))
            # Clicking Update downloads v2 and runs post-acquisition mod inspection, which discovers the local-mod conflict
            # and re-opens UpdatePreviewScreen naming the conflicting local jar.
            bridge.click(Selector(role="button", key="automodpack.update.apply", enabled=True), timeout=15.0)
            bridge.wait_until(
                lambda g: g.get("screenName") == "UpdatePreviewScreen" and "local-conflict-1.0.jar" in json.dumps(g),
                timeout=60.0,
                desc="post-acquisition preview names the conflicting local mod",
            )
            _shoot(bridge, "update-preview-local-conflict")
    finally:
        if client is not None:
            atlas.collect(client.game_dir, case.target.id)
            client.stop(force=True)
