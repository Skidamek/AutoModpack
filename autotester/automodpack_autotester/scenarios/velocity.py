"""AutoModpack behind Velocity: the AutoModpack Velocity plugin relays holepunch downloads over the proxy port."""
from __future__ import annotations

import hashlib
import json
import re
import secrets
import shutil
import time

from ..harness import TestCase
from ..mod_fixtures import write_valid_mod_fixture
from ..velocity import (
    AUTOMODPACK_MARKER,
    PCF_CONFIG,
    VelocityProxy,
    modrinth_jar,
    proxy_compatible_forge_jar,
    send_marked_login,
    velocity_version,
)
from . import (
    accept_certificate_and_confirm,
    minecraft_version,
    scenario,
    start_through_restart,
    wait_for_client_file,
)


# A backend's kicks for a player without AutoModpack (the nag message) and for an empty answer.
KICKS = ("Install the AutoModpack mod", "Install/Update modpack to join")


def _server_marker(name: str) -> str:
    return hashlib.sha256(f"automodpack-velocity:marker:{name}".encode()).hexdigest()[:20]


NEOVELOCITY_CONFIG = """[forwarding]
forwarding-secret = "{secret}"
forwarding-secret-type = "IN_LINE"

[compatibility]
login-custom-packet-catchall = true
"""


@scenario(
    "velocity-holepunch",
    description="Install, update and rejoin through Velocity; a relay to a server without AutoModpack never logs anyone in",
    groups=("velocity",),
)
def velocity_holepunch(case: TestCase) -> None:
    _velocity_holepunch(case)


@scenario(
    "velocity-limboapi",
    description="velocity-holepunch with LimboAPI finishing the player's login on the proxy",
    groups=("velocity",),
)
def velocity_limboapi(case: TestCase) -> None:
    _velocity_holepunch(case, proxy_plugins=(_limboapi(case),))


@scenario(
    "velocity-neovelocity",
    description="velocity-holepunch with a NeoForge backend taking modern forwarding through NeoVelocity",
    groups=("velocity",),
    # NeoVelocity's last releases cover 1.21 to 1.21.11; it has none for 26.x.
    targets=("1.21.11-neoforge", "1.21.10-neoforge", "1.21.8-neoforge", "1.21.5-neoforge", "1.21.4-neoforge", "1.21.1-neoforge"),
)
def velocity_neovelocity(case: TestCase) -> None:
    jar = modrinth_jar("neovelocity", loader="neoforge", minecraft=case.target.minecraft)
    assert jar is not None, f"NeoVelocity has no release for {case.target.minecraft}"
    _velocity_holepunch(case, backend_proxy_mod=jar, forwarding="modern")


@scenario(
    "velocity-ambassador",
    description="velocity-holepunch with Ambassador carrying the Forge login handshake",
    groups=("velocity",),
    loaders=("forge",),
)
def velocity_ambassador(case: TestCase) -> None:
    _velocity_holepunch(case, proxy_plugins=(_ambassador(),))


@scenario(
    "velocity-limbofilter",
    description="velocity-holepunch behind LimboFilter: the first join goes through its limbo check, the rejoin installs",
    groups=("velocity",),
)
def velocity_limbofilter(case: TestCase) -> None:
    _velocity_holepunch(
        case,
        proxy_plugins=(
            _limboapi(case),
            modrinth_jar("limbofilter", loader="velocity", version=LIMBOFILTER),
        ),
        limbo_first_join=True,
    )


@scenario(
    "velocity-switch",
    description="A server switch through Velocity replays the login answer; from 1.20.2 the configuration phase also checks the pack: a changed one installs",
    groups=("velocity",),
)
def velocity_switch(case: TestCase) -> None:
    _velocity_switch(case)


@scenario(
    "velocity-switch-ambassador",
    description="Ambassador turns a switch between Forge backends into a reconnect to the target, which checks the pack like a join",
    groups=("velocity",),
    loaders=("forge",),
)
def velocity_switch_ambassador(case: TestCase) -> None:
    _velocity_switch(case, proxy_plugins=(_ambassador(),), reconnects=True)


@scenario(
    "velocity-lobby-first",
    description="A player who first lands on a backend without AutoModpack still has the proxy's probe answer, so a switch to a required backend is not refused",
    groups=("velocity",),
    min_minecraft=(1, 20, 2),
)
def velocity_lobby_first(case: TestCase) -> None:
    marker_rel = "config/amp-velocity-marker.txt"
    timeouts = case.settings["timeouts"]
    lobby = None
    proxy = None
    try:
        with case.step("start a backend without AutoModpack and a required AutoModpack backend"):
            proxy_mod = proxy_compatible_forge_jar(case.target.minecraft) if case.target.loader == "neoforge" else None
            if proxy_mod is not None:
                exclude = ["**/.*", "**/.*/**", "**/*.{tmp,disabled,bak}", "kubejs/server_scripts/**", f"mods/{proxy_mod.name}", "config/proxy-compatible-forge.toml"]
                case.configure_server(connection_mode="HOLEPUNCH", overrides={"groups": {"main": {"exclude": exclude}}})
                case.stage_server_file("config/proxy-compatible-forge.toml", PCF_CONFIG)
                case.stage_server_file(f"mods/{proxy_mod.name}", proxy_mod.read_bytes())
            else:
                case.configure_server(connection_mode="HOLEPUNCH")
            case.stage_server_file(marker_rel, "lobby-first\n")
            fixture = case.case_dir / "lobby-fixture.jar"
            write_valid_mod_fixture(fixture, {"modId": "amp_lobby_fx", "version": "1.0.0", "marker": "lobby"}, case.target.minecraft)
            lobby = case.provider.create_server(case.target, case.settings, case.case_dir / "lobby" / "server", fixture)
            if proxy_mod is not None:
                for rel, content in ((f"mods/{proxy_mod.name}", proxy_mod.read_bytes()), ("config/proxy-compatible-forge.toml", PCF_CONFIG.encode())):
                    (lobby.server_dir / rel).parent.mkdir(parents=True, exist_ok=True)
                    (lobby.server_dir / rel).write_bytes(content)
            case.server.start()
            lobby.start()
            case.server.wait_ready(timeout=float(timeouts["serverStartSeconds"]))
            lobby.wait_ready(timeout=float(timeouts["serverStartSeconds"]))

        with case.step("start Velocity with the lobby first in the try list"):
            proxy = VelocityProxy(case.settings, minecraft_version(case.target), case.case_dir / "velocity", {"lobby": lobby.game_port, "modded": case.server.game_port}, try_order=["lobby"])
            proxy.start()
            proxy.wait_ready()
            address = f"{proxy.host}:{proxy.port}"

        client = case.client("default")
        with case.step("join the lobby, which sends no connect query"):
            client.start(fast_timers=case.fast_timers)
            bridge = client.wait_ready(timeout=float(timeouts["clientStartSeconds"]))
            bridge.connect(address)
            lobby.wait_for_log(r"amp_default joined the game", timeout=120.0)
            bridge.wait_in_world(timeout=120.0)

        with case.step("switch to the required backend, whose pack the client installs in the configuration phase"):
            proxy.command("send amp_default modded")
            bridge.wait_until(lambda s: not s.get("inWorld"), timeout=60.0, use_gui=False, desc="leave the world for the switch")
            accept_certificate_and_confirm(case, bridge, check_layout=False)
            wait_for_client_file(client, marker_rel, expected_text="lobby-first\n", timeout=120.0)
            assert not any(kick in proxy.logs() for kick in KICKS), "the required backend refused a player with AutoModpack"
            client.stop(force=False)
    finally:
        if proxy is not None:
            proxy.stop()
        if lobby is not None:
            lobby.stop(force=True)


def _velocity_switch(case: TestCase, *, proxy_plugins: tuple = (), reconnects: bool = False) -> None:
    marker_rel = "config/amp-velocity-marker.txt"
    timeouts = case.settings["timeouts"]
    second = None
    third = None
    proxy = None
    try:
        with case.step("start two AutoModpack backends serving one modpack, and one with its own certificate"):
            files = {marker_rel: b"switch-v1\n"}
            proxy_mod = proxy_compatible_forge_jar(case.target.minecraft) if case.target.loader == "neoforge" else None
            if proxy_mod is not None:
                # PCF rewrites its config on start, so the copied backend's would differ from the pack.
                exclude = ["**/.*", "**/.*/**", "**/*.{tmp,disabled,bak}", "kubejs/server_scripts/**", f"mods/{proxy_mod.name}", "config/proxy-compatible-forge.toml"]
                case.configure_server(connection_mode="HOLEPUNCH", overrides={"groups": {"main": {"exclude": exclude}}})
                files["config/proxy-compatible-forge.toml"] = PCF_CONFIG.encode()
                files[f"mods/{proxy_mod.name}"] = proxy_mod.read_bytes()
            else:
                case.configure_server(connection_mode="HOLEPUNCH")
            for rel, content in files.items():
                case.stage_server_file(rel, content)
            case.server.start()
            case.server.wait_ready(timeout=float(timeouts["serverStartSeconds"]))
            # The second backend is a copy: same files, generated pack and certificate, since a proxy is one origin to the client.
            second = case.provider.create_server(case.target, case.settings, case.case_dir / "second" / "server", case.artifact)
            shutil.copytree(case.server.server_dir / "automodpack", second.server_dir / "automodpack", ignore=shutil.ignore_patterns("*.lock"))
            for rel, content in files.items():
                (second.server_dir / rel).parent.mkdir(parents=True, exist_ok=True)
                (second.server_dir / rel).write_bytes(content)
            third = case.provider.create_server(case.target, case.settings, case.case_dir / "third" / "server", case.artifact)
            for rel, content in files.items():
                (third.server_dir / rel).parent.mkdir(parents=True, exist_ok=True)
                (third.server_dir / rel).write_bytes(content)
            (third.server_dir / "automodpack").mkdir(parents=True, exist_ok=True)
            shutil.copy2(case.server.server_dir / "automodpack" / "server.toml", third.server_dir / "automodpack" / "server.toml")
            second.start()
            third.start()
            second.wait_ready(timeout=float(timeouts["serverStartSeconds"]))
            third.wait_ready(timeout=float(timeouts["serverStartSeconds"]))

        with case.step("start Velocity with LoginPhaseProxy and AutoModpack Velocity"):
            proxy = VelocityProxy(case.settings, minecraft_version(case.target), case.case_dir / "velocity", {"first": case.server.game_port, "second": second.game_port, "third": third.game_port}, try_order=["first"], plugins=proxy_plugins)
            proxy.start()
            proxy.wait_ready()
            assert "Can't create plugin" not in proxy.logs(), "a proxy plugin failed to load on this Velocity"
            address = f"{proxy.host}:{proxy.port}"

        client = case.client("default")
        with case.step("install through Velocity and join the first backend"):
            client.start(fast_timers=case.fast_timers)
            bridge = client.wait_ready(timeout=float(timeouts["clientStartSeconds"]))
            bridge.connect(address)
            accept_certificate_and_confirm(case, bridge, check_layout=False)
            wait_for_client_file(client, marker_rel, expected_text="switch-v1\n", timeout=120.0)
            client.stop(force=False)
            bridge, _ = start_through_restart(case, client)
            bridge.connect(address)
            bridge.wait_in_world(timeout=120.0)

        def switch(server: str) -> None:
            proxy.command(f"send amp_default {server}")
            if reconnects:
                # Ambassador kicks a Forge client without clientresetpacket and sends its next login to the target.
                bridge.wait_until(lambda s: s.get("screenName") == "DisconnectedScreen", timeout=60.0, use_gui=False, desc="Ambassador's reconnect kick")
                bridge.connect(address)

        with case.step("switching to a backend with the same pack joins it"):
            switch("second")
            # Without the configuration-phase check, the second backend sees a client that cannot answer and kicks it.
            second.wait_for_log(r"amp_default joined the game", timeout=60.0)
            bridge.wait_in_world(timeout=60.0)
            assert not any(kick in proxy.logs() for kick in KICKS), "the switch was refused"

        if minecraft_version(case.target) < (1, 20, 2) and not reconnects:
            # No configuration phase: the switch replays the login answer and nothing more is checked.
            client.stop(force=False)
            return

        with case.step("switching back after the pack changed installs the change"):
            case.stage_server_file(marker_rel, "switch-v2\n")
            res = case.server.rcon("automodpack generate")
            assert res.returncode == 0, f"RCON generate failed: {res.output}"
            # The command returns before the pack is built, and a login during the build is refused.
            case.server.wait_for_log(r"\[Rcon: (PUBLISHED|NO_CHANGES|FAILED)", timeout=120.0)
            switch("first")
            bridge.wait_until(lambda s: not s.get("inWorld"), timeout=60.0, use_gui=False, desc="leave the world for the switch")
            accept_certificate_and_confirm(case, bridge, check_layout=False)
            wait_for_client_file(client, marker_rel, expected_text="switch-v2\n", timeout=120.0)

        with case.step("a switch to a backend with another certificate ends at the client, which never joins it"):
            client.stop(force=False)
            bridge, _ = start_through_restart(case, client)
            bridge.connect(address)
            bridge.wait_in_world(timeout=120.0)
            # One proxy address is one origin, so a backend with another certificate fails the pin the client holds.
            switch("third")
            # Under Ambassador the kick before the reconnect already logs a disconnect from third, so wait on the client.
            deadline = time.monotonic() + 120.0
            while "automodpack.pin.mismatch" not in client.game_log():
                assert time.monotonic() < deadline, "the client did not refuse the certificate"
                time.sleep(0.5)
            proxy.wait_for_log(r"amp_default -> third has disconnected", timeout=60.0)
            assert "amp_default joined the game" not in third.logs(tail=100000), "the client joined the backend it refused"
            client.stop(force=False)
    finally:
        if proxy is not None:
            proxy.stop()
        for server in (second, third):
            if server is not None:
                server.stop(force=True)


# LimboAPI's and LimboFilter's Modrinth versions are commit hashes: the LimboAPI 1.2.0 release, its first
# build for 26.4 (which needs Velocity 4.3.2), and a LimboFilter build for both.
LIMBOAPI = "a8134b3"
LIMBOAPI_26_4 = "81c1d04"
LIMBOFILTER = "486fd84"
# Ambassador's last release; it covers Forge 1.13 to 1.20.1.
AMBASSADOR = "1.4.5"
# Every new player takes the falling check only (no captcha), and must reconnect after passing it.
LIMBOFILTER_SETTINGS = {
    "check-state": "ONLY_POSITION",
    "check-state-non-toggled": "ONLY_POSITION",
    "check-state-toggle": "0",
    "need-to-reconnect": "0",
}


def _ambassador():
    jar = modrinth_jar("ambassador", loader="velocity", version=AMBASSADOR)
    assert jar is not None, f"Ambassador {AMBASSADOR} is not on Modrinth"
    return jar


def _limboapi(case: TestCase):
    version = LIMBOAPI_26_4 if velocity_version(case.settings, minecraft_version(case.target)) >= (4, 3, 2) else LIMBOAPI
    return modrinth_jar("limboapi", loader="velocity", version=version)


def _join_past_limbo(bridge, address: str) -> None:
    """Join until AutoModpack asks about the pack: LimboFilter checks a new player in its limbo world, then kicks and asks for a rejoin, and a check failed on a loaded machine runs again on that rejoin."""
    for _ in range(3):
        bridge.connect(address)
        state = bridge.wait_until(
            lambda s: s if s.get("inWorld") or s.get("screenName") == "FingerprintVerificationScreen" else None,
            timeout=120.0, use_gui=False, desc="the limbo check or AutoModpack's prompt",
        )
        if not state.get("inWorld"):
            return
        bridge.wait_until(lambda s: s.get("screenName") == "DisconnectedScreen", timeout=120.0, use_gui=False, desc="the limbo check kick")
    raise AssertionError("LimboFilter's check never passed")


def _velocity_holepunch(
    case: TestCase,
    *,
    proxy_plugins: tuple = (),
    backend_proxy_mod=None,
    forwarding: str = "none",
    limbo_first_join: bool = False,
) -> None:
    marker_rel = "config/amp-velocity-marker.txt"
    timeouts = case.settings["timeouts"]
    plain = None
    proxy = None
    try:
        with case.step("start a modded backend and a backend without AutoModpack"):
            secret = secrets.token_hex(12)
            proxy_mod = backend_proxy_mod
            if proxy_mod is None and case.target.loader == "neoforge":
                proxy_mod = proxy_compatible_forge_jar(case.target.minecraft)
                if proxy_mod is not None:
                    case.stage_server_file("config/proxy-compatible-forge.toml", PCF_CONFIG)
            elif proxy_mod is not None:
                case.stage_server_file("config/neovelocity-common.toml", NEOVELOCITY_CONFIG.format(secret=secret))
            if proxy_mod is not None:
                # Server-side only: keep it out of the pack the client syncs.
                exclude = ["**/.*", "**/.*/**", "**/*.{tmp,disabled,bak}", "kubejs/server_scripts/**", f"mods/{proxy_mod.name}"]
                case.configure_server(connection_mode="HOLEPUNCH", overrides={"groups": {"main": {"exclude": exclude}}})
                case.stage_server_file(f"mods/{proxy_mod.name}", proxy_mod.read_bytes())
            else:
                case.configure_server(connection_mode="HOLEPUNCH")
            case.stage_server_file(marker_rel, "velocity-v1\n")
            fixture = case.case_dir / "plain-fixture.jar"
            write_valid_mod_fixture(fixture, {"modId": "amp_plain_fx", "version": "1.0.0", "marker": "plain"}, case.target.minecraft)
            plain = case.provider.create_server(case.target, case.settings, case.case_dir / "plain" / "server", fixture)
            case.server.start()
            plain.start()
            case.server.wait_ready(timeout=float(timeouts["serverStartSeconds"]))
            plain.wait_ready(timeout=float(timeouts["serverStartSeconds"]))

        with case.step("start Velocity with LoginPhaseProxy and AutoModpack Velocity"):
            proxy = VelocityProxy(
                case.settings,
                minecraft_version(case.target),
                case.case_dir / "velocity",
                {"backend": case.server.game_port, "plain": plain.game_port},
                try_order=["backend"],
                proxy_toml='[routing]\nfallback-server = "plain"\n',
                plugins=proxy_plugins,
                forwarding=forwarding,
                secret=secret,
            )
            proxy.start()
            proxy.wait_ready()
            assert "Can't create plugin" not in proxy.logs(), "a proxy plugin failed to load on this Velocity"
            if limbo_first_join:
                # LimboFilter only reads a config it wrote itself, so let it write one and edit that.
                proxy.stop()
                config = case.case_dir / "velocity" / "plugins" / "limbofilter" / "config.yml"
                text = config.read_text(encoding="utf-8")
                for key, value in LIMBOFILTER_SETTINGS.items():
                    text = re.sub(rf"^(\s*{key}:) .*$", rf"\g<1> {value}", text, count=1, flags=re.MULTILINE)
                config.write_text(text, encoding="utf-8")
                proxy.start()
                proxy.wait_ready()
            address = f"{proxy.host}:{proxy.port}"

        with case.step("a download relayed to a server without AutoModpack is dropped before anyone logs in"):
            received = send_marked_login(proxy.host, proxy.port, marker=AUTOMODPACK_MARKER)
            assert received == b"", f"the relay passed {len(received)} bytes from an unclaimed server to the client"
            proxy.wait_for_log(r"Could not relay an AutoModpack download", timeout=30.0)
            assert "joined the game" not in plain.logs(tail=400), "the server without AutoModpack let the relayed login in"

        client = case.client("default")
        with case.step("join through Velocity and install"):
            client.start(fast_timers=case.fast_timers)
            bridge = client.wait_ready(timeout=float(timeouts["clientStartSeconds"]))
            if limbo_first_join:
                _join_past_limbo(bridge, address)
            else:
                bridge.connect(address)
            accept_certificate_and_confirm(case, bridge, check_layout=False)
            wait_for_client_file(client, marker_rel, expected_text="velocity-v1\n", timeout=120.0)

        game_dir = getattr(client, "game_dir", None)
        if game_dir is not None:
            with case.step("the client keeps the marker the proxy gave this backend"):
                markers = {json.loads(p.read_text(encoding="utf-8")).get("connection", {}).get("marker") for p in game_dir.glob("automodpack/**/connection.json")}
                assert _server_marker("backend") in markers, f"saved markers: {markers}"

        with case.step("publish an update and fetch it over the backend's marker"):
            case.stage_server_file(marker_rel, "velocity-v2\n")
            res = case.server.rcon("automodpack generate")
            assert res.returncode == 0, f"RCON generate failed: {res.output}"
            client.stop(force=False)
            bridge, _ = start_through_restart(case, client)
            bridge.connect(address)
            accept_certificate_and_confirm(case, bridge, check_layout=False)
            wait_for_client_file(client, marker_rel, expected_text="velocity-v2\n", timeout=120.0)

        with case.step("relaunch and join the backend through Velocity"):
            client.stop(force=False)
            bridge, _ = start_through_restart(case, client)
            bridge.connect(address)
            bridge.wait_in_world(timeout=120.0)
            time.sleep(5.0)
            logs = proxy.logs()
            assert "connection to backend encountered a problem" not in logs, "Velocity dropped the player after the join"
            assert "loginPhaseProxy" not in logs, "LoginPhaseProxy threw while handling a login"
            client.stop(force=False)
    finally:
        if proxy is not None:
            proxy.stop()
        if plain is not None:
            plain.stop(force=True)
