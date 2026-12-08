"""Group selection UI and category/platform/dependency scenario."""
from __future__ import annotations

import hashlib
import json
import time
import zipfile
from pathlib import Path

from ..bridge import BridgeClient, Selector, select_elements
from ..harness import TestCase
from . import scenario, wait_for_tls_fingerprint


def _stage_group_file(server_dir: Path, group_id: str, text: str) -> None:
    path = server_dir / "automodpack" / "host-modpack" / group_id / "config" / f"{group_id}.txt"
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(text, encoding="utf-8")


def _row_texts(gui: dict) -> list[str]:
    return [str(e.get("text") or "") for e in (gui.get("other") or ())]


def _row_checked(gui: dict, title: str) -> bool | None:
    for e in gui.get("other") or ():
        text = str(e.get("text") or "")
        if text.lower().startswith(title.lower()):
            return e.get("checked")
    return None


def _viewport_bounds(gui: dict) -> tuple[int, int]:
    lists = [e for e in (gui.get("other") or ()) if e.get("type") == "GroupSelectionList"]
    if lists:
        el = lists[0]
        top = int(el["y"])
        return top, top + int(el["height"])
    return 74, int(gui["screenHeight"]) - 40


def _scroll_row_into_view(bridge: BridgeClient, needle: str, *, max_steps: int = 12) -> dict:
    for _ in range(max_steps + 1):
        gui = bridge.gui()
        view_top, view_bottom = _viewport_bounds(gui)
        matches = [e for e in (gui.get("other") or ()) if needle.lower() in str(e.get("text") or "").lower()]
        if matches:
            el = matches[0]
            if int(el["y"]) >= view_top and int(el["y"]) + int(el["height"]) <= view_bottom:
                return el
        bridge.call("scroll", x=int(gui["screenWidth"]) // 2, y=int(gui["screenHeight"]) // 2, dx=0.0, dy=-3.0)
        time.sleep(0.1)
    raise AssertionError(f"Row containing {needle!r} never scrolled cleanly into view; gui={bridge.gui()}")


@scenario(
    "groups-ui",
    description="Verify category pick modes, dependency badges, platform dropdown visibility, and optional UI screenshots",
    groups=("ui", "groups"),
)
def groups_ui(case: TestCase) -> None:
    rich_overrides = {
        "modpack": {"name": "Skyward SMP", "auto-exclude-server-side-mods": "METADATA"},
        "categories": {
            "shaders": {"name": "Shaders", "description": "Pick one shader pack or leave disabled", "pick": "AT_MOST_ONE"},
            "lighting": {"name": "Lighting Style", "pick": "EXACTLY_ONE"},
            "extras": {"name": "Visual & QoL Extras", "description": "Optional client-side enhancements", "pick": "ANY"},
        },
        "groups": {
            "main": {"name": "Core", "description": "Core modpack files", "selection": "REQUIRED", "from-server": []},
            "iris": {"name": "Iris Shaders Engine", "selection": "AUTOMATIC"},
            "complementary": {
                "name": "Complementary Reimagined",
                "description": "Balanced lighting and reflections",
                "category": "shaders",
                "selection": "RECOMMENDED",
                "requires": ["iris"],
            },
            "bsl": {
                "name": "BSL Shaders",
                "description": "Warm stylized shaders",
                "category": "shaders",
                "selection": "OPTIONAL",
                "requires": ["iris"],
            },
            "warm": {"name": "Warm Torchlight", "description": "Cozy golden torches", "category": "lighting", "selection": "RECOMMENDED"},
            "crisp": {"name": "Crisp Daylight", "description": "Neutral daylight palette", "category": "lighting", "selection": "OPTIONAL"},
            "minimap": {"name": "Xaero's Minimap", "description": "HUD map and waypoints", "category": "extras", "selection": "RECOMMENDED"},
            "zoom": {"name": "Zoomify", "description": "Smooth spyglass zoom", "category": "extras", "selection": "OPTIONAL"},
            "waypoints": {
                "name": "Shared Waypoints",
                "description": "Sync waypoints with teammates",
                "category": "extras",
                "selection": "OPTIONAL",
                "requires": ["minimap"],
            },
            "audio": {"name": "Ambient Sounds", "description": "Biome soundscape overhaul", "selection": "OPTIONAL", "conflicts": ["zoom"]},
        },
    }

    with case.step("stage multi-category server.toml"):
        case.configure_server(connection_mode="HOLEPUNCH", overrides=rich_overrides)
        for gid in ("main", "iris", "complementary", "bsl", "warm", "crisp", "minimap", "zoom", "waypoints", "audio"):
            _stage_group_file(case.server.server_dir, gid, f"{gid}-content\n")

    render = case.provider.capabilities.rendered_ui
    client = case.client("default")
    with case.step("boot server and client and open GroupSelectionScreen"):
        case.server.start()
        client.start(fast_timers=case.fast_timers, render=render)
        case.server.wait_ready(timeout=float(case.settings["timeouts"]["serverStartSeconds"]))
        fp = wait_for_tls_fingerprint(case, timeout=60.0)
        bridge = client.wait_ready(timeout=float(case.settings["timeouts"]["clientStartSeconds"]))
        bridge.connect(f"{case.server.host}:{case.server.game_port}#amp1={fp}")
        bridge.wait_screen("PackConfirmScreen", timeout=60.0)
        bridge.assert_layout_clean()
        if render:
            time.sleep(0.25)
            bridge.screenshot("pack_confirm_matched")
        bridge.click(Selector(role="button", key="automodpack.confirm.customize", enabled=True), timeout=15.0)
        bridge.wait_screen("GroupSelectionScreen", timeout=30.0)
        bridge.assert_layout_clean()

    with case.step("verify included-automatically section, hidden OS dropdown, dependency badges, and pairwise conflict"):
        gui = bridge.gui()
        texts = "\n".join(_row_texts(gui))
        assert "Included automatically" in texts, f"REQUIRED/AUTOMATIC groups must surface under their own section: {texts}"
        assert "Core" in texts, "REQUIRED group must be listed under Included automatically"
        assert "Iris Shaders Engine" in texts, "AUTOMATIC group required by the default shader must be listed as included"
        assert "Required by: Complementary Reimagined" in texts, "active AUTOMATIC group must name its dependents"
        assert any(t.startswith("Core") and t.endswith("Required") for t in _row_texts(gui)), "REQUIRED group must say it is required"
        assert "Complementary Reimagined" in texts
        assert not select_elements(gui, Selector(key="automodpack.selection.platformButton")), "OS dropdown must hide when no platforms are declared"
        assert any("None" in t for t in _row_texts(gui)), "AT_MOST_ONE category must expose None radio option"
        if render:
            time.sleep(0.25)
            bridge.screenshot("group_selection_top")

        bridge.click(Selector(role="other", text="None"), timeout=10.0)
        bridge.wait_until(
            lambda g: "Iris Shaders Engine" not in "\n".join(_row_texts(g)),
            timeout=10.0,
            desc="AUTOMATIC group hidden once nothing requires it",
        )
        bridge.click(Selector(role="other", text="Complementary Reimagined"), timeout=10.0)
        bridge.wait_until(
            lambda g: any(t.startswith("Iris Shaders Engine") for t in _row_texts(g)),
            timeout=10.0,
            desc="AUTOMATIC group back once its dependent is selected again",
        )

        _scroll_row_into_view(bridge, "Zoomify")
        bridge.click(Selector(role="other", text="Zoomify"), timeout=10.0)
        bridge.wait_until(lambda g: _row_checked(g, "Zoomify") is True, timeout=10.0, desc="Zoomify selected")

        _scroll_row_into_view(bridge, "Ambient Sounds")
        bridge.click(Selector(role="other", text="Ambient Sounds"), timeout=10.0)
        bridge.wait_until(
            lambda g: _row_checked(g, "Ambient Sounds") is True and _row_checked(g, "Zoomify") is False,
            timeout=10.0,
            desc="declared conflict turns the other selected group off",
        )

        _scroll_row_into_view(bridge, "Shared Waypoints")
        bridge.click(Selector(role="other", text="Shared Waypoints"), timeout=10.0)
        bridge.wait_until(
            lambda g: any("Required by: Shared Waypoints" in t for t in _row_texts(g)),
            timeout=10.0,
            desc="dependency badge after selecting Shared Waypoints",
        )

        _scroll_row_into_view(bridge, "Included automatically")
        _scroll_row_into_view(bridge, "Iris Shaders Engine")
        bridge.assert_layout_clean()
        if render:
            time.sleep(0.25)
            bridge.screenshot("group_selection_bottom")

    with case.step("reload with platform-restricted group and verify OS dropdown + unavailability"):
        bridge.disconnect()
        bridge.wait_screen("TitleScreen", timeout=20.0)
        rich_overrides["groups"]["win_only"] = {
            "name": "Windows Audio Bridge",
            "description": "Windows-only spatial audio integration",
            "category": "extras",
            "selection": "OPTIONAL",
            "compatible-platforms": ["windows"],
        }
        rich_overrides["groups"]["win_core"] = {
            "name": "Windows Runtime",
            "description": "Required only on Windows",
            "selection": "REQUIRED",
            "compatible-platforms": ["windows"],
        }
        case.configure_server(connection_mode="HOLEPUNCH", overrides=rich_overrides)
        _stage_group_file(case.server.server_dir, "win_only", "win-only\n")
        _stage_group_file(case.server.server_dir, "win_core", "win-core\n")
        assert case.server.rcon("automodpack config reload").returncode == 0
        assert case.server.rcon("automodpack generate").returncode == 0
        # Generation runs off the command thread and refuses connections while it runs, so wait for its report.
        case.server.wait_for_log(r"\[Rcon: (PUBLISHED|NO_CHANGES|FAILED)", timeout=120.0)

        bridge.connect(f"{case.server.host}:{case.server.game_port}#amp1={fp}")
        bridge.wait_screen("PackConfirmScreen", timeout=60.0)
        bridge.click(Selector(role="button", key="automodpack.confirm.customize", enabled=True), timeout=15.0)
        bridge.wait_screen("GroupSelectionScreen", timeout=30.0)
        gui_plat = bridge.gui()
        assert select_elements(gui_plat, Selector(text="OS:")), "OS dropdown must appear once compatible-platforms are declared"
        plat_texts = "\n".join(_row_texts(gui_plat))
        if case.provider.capabilities.os_family == "windows":
            assert "Windows Runtime" in plat_texts, "OS-scoped REQUIRED group must be included on its own platform"
        else:
            assert "Windows Runtime" not in plat_texts, "OS-scoped REQUIRED group must stay out of Included automatically on another OS"
        bridge.assert_layout_clean()
        if render:
            time.sleep(0.25)
            bridge.screenshot("group_selection_platforms")

        row = _scroll_row_into_view(bridge, "Windows Audio Bridge")
        if case.provider.capabilities.os_family != "windows":
            assert "Not available on" in str(row.get("text") or ""), f"Expected platform incompatibility badge on row: {row}"
            assert row.get("enabled") is False
        bridge.assert_layout_clean()
        if render:
            time.sleep(0.25)
            bridge.screenshot("group_selection_platforms_row")
        client.stop(force=False)


@scenario(
    "ui-gallery",
    description="Capture rendered screenshots of PackConfirm, InstalledModpacks, ModpackSettings, Timeline & Storage, and UpdatePreview",
    groups=("ui",),
)
def ui_gallery(case: TestCase) -> None:
    with case.step("stage server with groups"):
        case.configure_server(
            connection_mode="HOLEPUNCH",
            overrides={
                "modpack": {"name": "Skyward SMP", "auto-exclude-server-side-mods": "METADATA"},
                "categories": {
                    "shaders": {"name": "Shaders", "pick": "AT_MOST_ONE"},
                    "extras": {"name": "Extras", "pick": "ANY"},
                },
                "groups": {
                    "main": {"name": "Core", "selection": "REQUIRED", "from-server": []},
                    "complementary": {"name": "Complementary Reimagined", "category": "shaders", "selection": "RECOMMENDED"},
                    "bsl": {"name": "BSL Shaders", "category": "shaders", "selection": "OPTIONAL"},
                    "minimap": {"name": "Xaero's Minimap", "category": "extras", "selection": "RECOMMENDED"},
                    "zoom": {"name": "Zoomify", "category": "extras", "selection": "RECOMMENDED"},
                    "audio": {"name": "Ambient Sounds", "category": "extras", "selection": "RECOMMENDED"},
                },
            },
        )
        for gid in ("main", "complementary", "bsl", "minimap", "zoom", "audio"):
            _stage_group_file(case.server.server_dir, gid, f"{gid}-content\n")
        pack_jar = case.server.server_dir / "automodpack" / "host-modpack" / "main" / "mods" / "skyward-example-1.0.0.jar"
        pack_jar.parent.mkdir(parents=True, exist_ok=True)
        with zipfile.ZipFile(pack_jar, "w") as zf:
            zf.writestr("fabric.mod.json", '{"schemaVersion":1,"id":"skyward_example","version":"1.0.0","name":"Skyward Example"}')

    render = case.provider.capabilities.rendered_ui
    client = case.client("default")
    with case.step("connect, screenshot PackConfirmScreen (matched), and install"):
        case.server.start()
        client.start(fast_timers=case.fast_timers, render=render)
        case.server.wait_ready(timeout=float(case.settings["timeouts"]["serverStartSeconds"]))
        fp = wait_for_tls_fingerprint(case, timeout=60.0)
        bridge = client.wait_ready(timeout=float(case.settings["timeouts"]["clientStartSeconds"]))
        bridge.connect(f"{case.server.host}:{case.server.game_port}#amp1={fp}")
        bridge.wait_screen("PackConfirmScreen", timeout=60.0)
        bridge.assert_layout_clean()
        if render:
            time.sleep(0.25)
            bridge.screenshot("pack_confirm_matched")
        bridge.click(Selector(role="button", key="automodpack.firstConnect.download", enabled=True), timeout=15.0)
        bridge.wait_until(
            lambda s: s.get("screenName") in ("JoinMultiplayerScreen", "TitleScreen", "DisconnectedScreen", "Restart") or s.get("inWorld"),
            timeout=90.0,
            use_gui=False,
            desc="install completes",
        )

    with case.step("open InstalledModpacksScreen, Timeline & Storage, and ModpackSettingsScreen"):
        if bridge.state().get("inWorld"):
            bridge.disconnect()
            bridge.wait_until(lambda s: not s.get("inWorld"), timeout=20.0, use_gui=False, desc="disconnected from world")
        if bridge.state().get("screenName") != "JoinMultiplayerScreen":
            if bridge.state().get("screenName") != "TitleScreen":
                bridge.key(256)
                bridge.wait_until(lambda s: s.get("screenName") in ("TitleScreen", "JoinMultiplayerScreen"), timeout=20.0, use_gui=False, desc="back to title or multiplayer")
            if bridge.state().get("screenName") == "TitleScreen":
                bridge.click(Selector(role="button", key="menu.multiplayer", enabled=True), timeout=15.0)
                bridge.wait_screen("JoinMultiplayerScreen", timeout=30.0)
        bridge.click(Selector(role="button", key="automodpack.packManager.button", enabled=True), timeout=15.0)
        bridge.wait_screen("InstalledModpacksScreen", timeout=30.0)
        bridge.wait_until(lambda g: any("Skyward SMP" in t for t in _row_texts(g)), timeout=20.0, desc="installed pack loaded")
        bridge.assert_layout_clean()
        if render:
            time.sleep(0.25)
            bridge.screenshot("installed_modpacks")

        bridge.click(Selector(role="button", key="automodpack.management.timelineAndStorage", enabled=True), timeout=15.0)
        bridge.wait_screen("StateHistoryScreen", timeout=30.0)
        bridge.wait_until(lambda g: len(_row_texts(g)) > 0, timeout=20.0, desc="timeline loaded")
        bridge.assert_layout_clean()
        if render:
            time.sleep(0.25)
            bridge.screenshot("timeline_and_storage")

        bridge.click(Selector(role="button", key="automodpack.back", enabled=True), timeout=15.0)
        bridge.wait_screen("InstalledModpacksScreen", timeout=30.0)
        bridge.click(Selector(role="other", text="Skyward SMP"), timeout=15.0)
        bridge.wait_screen("ModpackSettingsScreen", timeout=30.0)
        bridge.assert_layout_clean()
        if render:
            time.sleep(0.25)
            bridge.screenshot("modpack_settings")

        bridge.click(Selector(role="button", key="automodpack.management.groups", enabled=True), timeout=15.0)
        bridge.wait_screen("GroupSelectionScreen", timeout=30.0)
        bridge.assert_layout_clean()
        if render:
            time.sleep(0.25)
            bridge.screenshot("settings_groups")
        bridge.click(Selector(role="button", key="automodpack.back", enabled=True), timeout=15.0)
        bridge.wait_screen("ModpackSettingsScreen", timeout=30.0)

        bridge.click(Selector(role="button", key="automodpack.management.history", enabled=True), timeout=15.0)
        bridge.wait_screen("ContentHistoryScreen", timeout=30.0)
        bridge.assert_layout_clean()
        if render:
            time.sleep(0.25)
            bridge.screenshot("content_history")
        bridge.key(256)
        bridge.wait_screen("ModpackSettingsScreen", timeout=30.0)

        bridge.click(Selector(role="button", key="automodpack.back", enabled=True), timeout=15.0)
        bridge.wait_screen("InstalledModpacksScreen", timeout=30.0)
        bridge.click(Selector(role="button", key="automodpack.pinnedMods.button", enabled=True), timeout=15.0)
        bridge.wait_screen("PinnedModsScreen", timeout=30.0)
        # Pinned Mods lists the player's own mods/ jars. Forge loads the pack from AutoModpack's storage, so its list is legitimately empty.
        if case.target.loader == "forge":
            time.sleep(1.0)
        else:
            bridge.wait_until(lambda g: len(_row_texts(g)) > 0, timeout=20.0, desc="pinned mods loaded")
        bridge.assert_layout_clean()
        if render:
            time.sleep(0.25)
            bridge.screenshot("pinned_mods")
        bridge.click(Selector(role="button", key="automodpack.back", enabled=True), timeout=15.0)
        bridge.wait_screen("InstalledModpacksScreen", timeout=30.0)
        bridge.click(Selector(role="other", text="Skyward SMP"), timeout=15.0)
        bridge.wait_screen("ModpackSettingsScreen", timeout=30.0)

    with case.step("publish v2 and screenshot UpdatePreviewScreen"):
        _stage_group_file(case.server.server_dir, "main", "main-content-v2\n")
        assert case.server.rcon("automodpack generate").returncode == 0
        case.server.wait_for_log(r"\[Rcon: (PUBLISHED|NO_CHANGES|FAILED)", timeout=120.0)
        bridge.click(Selector(role="button", key="automodpack.management.update", enabled=True), timeout=15.0)
        bridge.wait_until(
            lambda s: s.get("screenName") in ("UpdatePreviewScreen", "FingerprintVerificationScreen"),
            timeout=60.0,
            use_gui=False,
            desc="update preview or fingerprint check",
        )
        if bridge.state().get("screenName") == "FingerprintVerificationScreen":
            bridge.type_text(Selector(role="textfield"), fp, timeout=10.0)
            bridge.click(Selector(role="button", key="automodpack.validation.verify", enabled=True), timeout=15.0)
            bridge.wait_screen("UpdatePreviewScreen", timeout=60.0)
        bridge.assert_layout_clean()
        if render:
            time.sleep(0.25)
            bridge.screenshot("update_preview")
        bridge.click(Selector(role="button", key="automodpack.update.apply", enabled=True), timeout=15.0)
        bridge.wait_until(
            lambda s: s.get("screenName") in ("Restart", "InstalledModpacksScreen", "ModpackSettingsScreen") or s.get("inWorld"),
            timeout=120.0,
            use_gui=False,
            desc="v2 update applies",
        )
        if bridge.state().get("screenName") == "Restart":
            if render:
                time.sleep(0.25)
                bridge.screenshot("restart_prompt")
            bridge.click(Selector(role="button", key="automodpack.restart.cancel", enabled=True), timeout=15.0)
            bridge.wait_until(
                lambda s: s.get("screenName") in ("TitleScreen", "JoinMultiplayerScreen", "InstalledModpacksScreen", "ModpackSettingsScreen") or s.get("inWorld"),
                timeout=60.0,
                use_gui=False,
                desc="restart prompt dismissed",
            )
        if bridge.state().get("screenName") == "TitleScreen":
            bridge.click(Selector(role="button", key="menu.multiplayer", enabled=True), timeout=15.0)
            bridge.wait_screen("JoinMultiplayerScreen", timeout=30.0)
        if bridge.state().get("screenName") == "JoinMultiplayerScreen":
            bridge.click(Selector(role="button", key="automodpack.packManager.button", enabled=True), timeout=15.0)
            bridge.wait_screen("InstalledModpacksScreen", timeout=30.0)
        if bridge.state().get("screenName") == "ModpackSettingsScreen":
            bridge.click(Selector(role="button", key="automodpack.back", enabled=True), timeout=15.0)
            bridge.wait_screen("InstalledModpacksScreen", timeout=30.0)
        bridge.click(Selector(role="button", key="automodpack.management.timelineAndStorage", enabled=True), timeout=15.0)
        bridge.wait_screen("StateHistoryScreen", timeout=30.0)
        bridge.wait_until(lambda g: sum(1 for t in _row_texts(g) if "Skyward SMP" in t) >= 2, timeout=20.0, desc="timeline grows after update")
        bridge.click(Selector(role="other", text="Skyward SMP installed"), timeout=15.0)
        bridge.assert_layout_clean()
        if render:
            time.sleep(0.25)
            bridge.screenshot("timeline_restore_details")
        bridge.click(Selector(role="button", key="automodpack.stateHistory.files", enabled=True), timeout=15.0)
        bridge.wait_screen("ChangeBrowserScreen", timeout=30.0)
        bridge.click(Selector(role="other", text="config/minimap.txt"), timeout=15.0)
        bridge.assert_layout_clean()
        if render:
            time.sleep(0.25)
            bridge.screenshot("timeline_files")
        bridge.click(Selector(role="button", key="automodpack.browser.showFolders", enabled=True), timeout=15.0)
        bridge.assert_layout_clean()
        if render:
            time.sleep(0.25)
            bridge.screenshot("timeline_files_folders")
        bridge.click(Selector(role="button", key="automodpack.browser.showFlatList", enabled=True), timeout=15.0)
        bridge.click(Selector(role="button", key="automodpack.browser.showAllFiles", enabled=True), timeout=15.0)
        bridge.wait_until(lambda s: s.get("screenName") == "ChangeBrowserScreen", timeout=10.0, use_gui=False, desc="all-file view")
        if render:
            time.sleep(0.25)
            bridge.screenshot("timeline_files_all")
        bridge.click(Selector(role="button", key="automodpack.back", enabled=True), timeout=15.0)
        bridge.wait_screen("StateHistoryScreen", timeout=30.0)
        client.stop(force=False)

    with case.step("stage 8 unverified mods + 2 local client mods and screenshot PackConfirmScreen (unverified rich)"):
        for idx in range(1, 9):
            jar_path = case.server.server_dir / "automodpack" / "host-modpack" / "main" / "mods" / f"custom-pack-mod-{idx:02d}.jar"
            jar_path.parent.mkdir(parents=True, exist_ok=True)
            with zipfile.ZipFile(jar_path, "w") as zf:
                zf.writestr("META-INF/MANIFEST.MF", f"Manifest-Version: 1.0\nX-Test-Mod: {idx}\n")
        assert case.server.rcon("automodpack generate").returncode == 0
        case.server.wait_for_log(r"\[Rcon: (PUBLISHED|NO_CHANGES|FAILED)", timeout=120.0)
        client2 = case.client("fresh-unverified")
        for idx in range(1, 3):
            local_jar = client2.game_dir / "mods" / f"player-local-mod-{idx}.jar"
            local_jar.parent.mkdir(parents=True, exist_ok=True)
            with zipfile.ZipFile(local_jar, "w") as zf:
                zf.writestr("META-INF/MANIFEST.MF", f"Manifest-Version: 1.0\nX-Local-Mod: {idx}\n")
        client2.start(fast_timers=False, render=render)
        bridge2 = client2.wait_ready(timeout=float(case.settings["timeouts"]["clientStartSeconds"]))
        bridge2.connect(f"{case.server.host}:{case.server.game_port}#amp1={fp}")
        bridge2.wait_screen("PackConfirmScreen", timeout=60.0)
        bridge2.assert_layout_clean()
        if render:
            time.sleep(0.25)
            bridge2.screenshot("pack_confirm_unverified_rich")
        client2.stop(force=False)


def _rewrite_installed_mc_version(game_dir: Path, target_mc: str, *, deactivate: bool = False) -> None:
    client_dir = game_dir / "automodpack" / "client"
    state_path = client_dir / "state.json"
    state = json.loads(state_path.read_text(encoding="utf-8"))
    if state.get("active") and state["active"].get("manifest"):
        state["active"]["manifest"]["mcVersion"] = target_mc
    if deactivate:
        state["active"] = None
    state_path.write_text(json.dumps(state), encoding="utf-8")

    history_dir = client_dir / "history"
    objects_dir = game_dir / "automodpack" / "objects"
    if history_dir.is_dir():
        for head_path in history_dir.glob("*/head.json"):
            head = json.loads(head_path.read_text(encoding="utf-8"))
            if head.get("policy"):
                head["policy"]["mcVersion"] = target_mc
                policy_bytes = json.dumps(head["policy"], separators=(",", ":")).encode("utf-8")
                new_sha1 = hashlib.sha1(policy_bytes).hexdigest()
                head["policySha1"] = new_sha1
                obj_path = objects_dir / new_sha1[:2] / new_sha1
                obj_path.parent.mkdir(parents=True, exist_ok=True)
                obj_path.write_bytes(policy_bytes)
                journal_path = head_path.parent / "journal.jsonl"
                if journal_path.is_file():
                    lines = []
                    for line in journal_path.read_text(encoding="utf-8").splitlines():
                        if not line.strip():
                            continue
                        entry = json.loads(line)
                        entry["policySha1"] = new_sha1
                        lines.append(json.dumps(entry, separators=(",", ":")))
                    journal_path.write_text("\n".join(lines) + "\n", encoding="utf-8")
            head_path.write_text(json.dumps(head), encoding="utf-8")


@scenario(
    "version-mismatch-ui",
    description="Capture preload version-mismatch toast and activation version-switch banners (manual and automatic)",
    groups=("ui",),
)
def version_mismatch_ui(case: TestCase) -> None:
    with case.step("install a verified files-only-content pack"):
        case.configure_server(
            connection_mode="HOLEPUNCH",
            overrides={
                "modpack": {"name": "Skyward SMP"},
                "groups": {"main": {"name": "Core", "selection": "REQUIRED", "from-server": []}},
            },
        )
        _stage_group_file(case.server.server_dir, "main", "hello-v1\n")
        render = case.provider.capabilities.rendered_ui
        client = case.client("default")
        case.server.start()
        client.start(fast_timers=case.fast_timers, render=render)
        case.server.wait_ready(timeout=float(case.settings["timeouts"]["serverStartSeconds"]))
        fp = wait_for_tls_fingerprint(case, timeout=60.0)
        bridge = client.wait_ready(timeout=float(case.settings["timeouts"]["clientStartSeconds"]))
        bridge.connect(f"{case.server.host}:{case.server.game_port}#amp1={fp}")
        bridge.wait_screen("PackConfirmScreen", timeout=60.0)
        bridge.click(Selector(role="button", key="automodpack.firstConnect.download", enabled=True), timeout=15.0)
        bridge.wait_until(
            lambda s: s.get("screenName") in ("Restart", "TitleScreen") or s.get("inWorld"),
            timeout=120.0,
            use_gui=False,
            desc="initial pack install finishes",
        )
        client.stop(force=False)
        case.server.stop(force=False)

    with case.step("relaunch with mismatched active mcVersion and screenshot main-menu toast"):
        _rewrite_installed_mc_version(client.game_dir, "1.20.1", deactivate=False)
        client.start(fast_timers=case.fast_timers, render=render)
        bridge = client.wait_ready(timeout=float(case.settings["timeouts"]["clientStartSeconds"]))
        assert "skipping launch sync and modpack load" in client.game_log() or "skipping modpack load" in client.game_log(), (
            "expected preload version gate to skip incompatible active pack"
        )
        if render:
            time.sleep(0.35)
            bridge.screenshot("preload_version_mismatch_toast")
        client.stop(force=False)

    with case.step("activate incompatible pack without launcher metadata and screenshot manual switch banner"):
        _rewrite_installed_mc_version(client.game_dir, "1.20.1", deactivate=True)
        client.start(fast_timers=case.fast_timers, render=render)
        bridge = client.wait_ready(timeout=float(case.settings["timeouts"]["clientStartSeconds"]))
        bridge.click(Selector(role="button", key="menu.multiplayer", enabled=True), timeout=15.0)
        bridge.wait_screen("JoinMultiplayerScreen", timeout=30.0)
        bridge.click(Selector(role="button", key="automodpack.packManager.button", enabled=True), timeout=15.0)
        bridge.wait_screen("InstalledModpacksScreen", timeout=30.0)
        bridge.wait_until(lambda g: any("Skyward SMP" in t for t in _row_texts(g)), timeout=20.0, desc="inactive pack listed")
        bridge.click(Selector(role="other", text="Skyward SMP"), timeout=15.0)
        bridge.wait_screen("ModpackSettingsScreen", timeout=30.0)
        bridge.click(Selector(role="button", key="automodpack.management.activate", enabled=True), timeout=15.0)
        bridge.wait_screen("UpdatePreviewScreen", timeout=30.0)
        bridge.assert_layout_clean()
        if render:
            time.sleep(0.25)
            bridge.screenshot("activate_manual_version_switch")
        bridge.click(Selector(role="button", key="automodpack.back", enabled=True), timeout=15.0)
        bridge.wait_screen("ModpackSettingsScreen", timeout=30.0)

    with case.step("add Prism mmc-pack.json, activate again, and screenshot automatic switch banner"):
        mmc_pack = client.game_dir.parent / "mmc-pack.json"
        mmc_pack.write_text(
            json.dumps(
                {
                    "formatVersion": 1,
                    "components": [
                        {"uid": "net.minecraft", "version": case.target.minecraft},
                        {"uid": "net.fabricmc.fabric-loader", "version": "0.16.10"},
                    ],
                }
            ),
            encoding="utf-8",
        )
        bridge.click(Selector(role="button", key="automodpack.management.activate", enabled=True), timeout=15.0)
        bridge.wait_screen("UpdatePreviewScreen", timeout=30.0)
        bridge.assert_layout_clean()
        if render:
            time.sleep(0.25)
            bridge.screenshot("activate_auto_version_switch")
        client.stop(force=False)
