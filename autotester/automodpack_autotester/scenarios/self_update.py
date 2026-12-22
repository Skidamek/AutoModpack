"""A default client follows the server's AutoModpack release: the running jar replaces itself with the published one."""
from __future__ import annotations

import hashlib
import re
import shutil
import time
import zipfile
from pathlib import Path

from ..bridge import Selector
from ..harness import TestCase
from ..mods import resolve_mod
from . import accept_certificate_and_confirm, scenario

_RELEASE_VERSION = "5.0.0-rc.10"
_RELEASE = {
    "url": f"https://cdn.modrinth.com/data/k68glP2e/versions/GMzPMYIO/automodpack-{_RELEASE_VERSION}.jar",
    "sha512": "51fcdeb2079e6206c4d88830134c9e1e1c055fab408d848a3ae22dabcbca81f32036c27a39e9586abd8515228e9714efab3ac65988026a61c4b655f803199086",
}
_OLDER_VERSION = "5.0.0-rc.9"
_METADATA = re.compile(rb'^(\s*"?version"?\s*[:=]\s*)"[^"]+"', re.MULTILINE)


def _as_older_build(jar: Path, out: Path) -> Path:
    """The jar under test, calling itself older than the release its server runs."""
    out.parent.mkdir(parents=True, exist_ok=True)
    with zipfile.ZipFile(jar) as source, zipfile.ZipFile(out, "w") as target:
        for entry in source.infolist():
            data = source.read(entry)
            if entry.filename in ("fabric.mod.json", "META-INF/mods.toml", "META-INF/neoforge.mods.toml"):
                data, count = _METADATA.subn(rb'\g<1>"' + _OLDER_VERSION.encode() + b'"', data, count=1)
                assert count == 1, f"no version in {entry.filename}"
            target.writestr(entry, data)
    return out


def _wait_release_booted(client, release: Path, timeout: float) -> None:
    """The released jar carries no test bridge. It copies itself for its helper early in a boot, which names the build that runs, and then the game has to finish loading."""
    running = f"automodpack/helper/automodpack-update-helper-{hashlib.sha1(release.read_bytes()).hexdigest()}.jar"
    deadline = time.monotonic() + timeout
    while not (client.game_file_exists(running) and "textures/atlas/paintings.png-atlas" in client.game_log()):
        assert client.alive(), f"the release exited early\n{client.game_log()[-4000:]}"
        assert time.monotonic() < deadline, f"the release did not boot within {timeout:.0f}s\n{client.game_log()[-4000:]}"
        time.sleep(0.5)


def _follow_server(case: TestCase, *, linked_instance: bool = False) -> None:
    release = resolve_mod(_RELEASE)
    case.use_server_artifact(release)
    client = case.client("default")
    client.artifact = _as_older_build(case.artifact, case.case_dir / f"automodpack-{_OLDER_VERSION}.jar")
    old_rel, new_rel = f"mods/{client.artifact.name}", f"mods/{release.name}"
    timeouts = case.settings["timeouts"]

    with case.step(f"boot a {_RELEASE_VERSION} server and a client on {_OLDER_VERSION}"):
        case.configure_server()
        case.stage_server_file("config/amp-follow/marker.txt", "v1\n")
        if linked_instance:
            client.link_game_dir()
        case.server.start()
        client.start(fast_timers=case.fast_timers)
        case.server.wait_ready(timeout=float(timeouts["serverStartSeconds"]))
        bridge = client.wait_ready(timeout=float(timeouts["clientStartSeconds"]))

    with case.step("join: the client downloads the server's release and asks for a restart"):
        bridge.connect(f"{case.server.host}:{case.server.game_port}")
        accept_certificate_and_confirm(case, bridge, check_layout=False)
        bridge.click(Selector(role="button", key="automodpack.restart.confirm", enabled=True), timeout=30.0)
        client.wait_exit(timeout=60.0)
        client.stop(force=False)

    with case.step("only the release is left in mods, and it boots"):
        deadline = time.monotonic() + 60.0
        while client.game_file_exists(old_rel) or client.game_file_exists("automodpack/self-update.json"):
            assert time.monotonic() < deadline, f"the swap never finished\n{client.read_game_file('automodpack/helper/last-helper-run.log')}"
            time.sleep(0.5)
        assert client.game_file_exists(new_rel), "the release is not in mods"
        client.artifact = release
        client.start(fast_timers=case.fast_timers)
        _wait_release_booted(client, release, float(timeouts["clientStartSeconds"]))
        client.stop(force=True)


@scenario(
    "self-update-follows-server",
    description="A default client on an older build installs the server's published release and boots it",
    groups=("release", "self-update"),
)
def self_update_follows_server(case: TestCase) -> None:
    _follow_server(case)


@scenario(
    "self-update-linked-instance",
    description="The same when the launcher's instance directory is a link or junction",
    groups=("release", "self-update"),
)
def self_update_linked_instance(case: TestCase) -> None:
    _follow_server(case, linked_instance=True)
