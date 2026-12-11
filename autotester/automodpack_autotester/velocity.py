"""A pinned Velocity proxy with LoginPhaseProxy and the AutoModpack Velocity plugin, plus a raw holepunch login."""
from __future__ import annotations

import hashlib
import json
import os
import re
import secrets
import shutil
import socket
import struct
import urllib.parse
import urllib.request
from pathlib import Path

from filelock import FileLock

from .config import REPO_ROOT, shared_cache_root
from .java import java_bin
from .mods import _fetch
from .process import ManagedProcess, PortReservation

_USER_AGENT = "automodpack-autotester"
_DEFAULTS = {"version": "4.3.1", "build": 45, "loginPhaseProxy": "0.2.0-beta"}


def _settings(settings: dict) -> dict:
    """Settings velocity.*, with $AUTOMODPACK_VELOCITY_VERSION and $AUTOMODPACK_VELOCITY_BUILD overriding the pinned build."""
    cfg = {**_DEFAULTS, **(settings.get("velocity") or {})}
    if os.environ.get("AUTOMODPACK_VELOCITY_VERSION"):
        cfg["version"] = os.environ["AUTOMODPACK_VELOCITY_VERSION"]
        cfg["build"] = int(os.environ["AUTOMODPACK_VELOCITY_BUILD"])
    cfg.setdefault("java", 25 if int(cfg["version"].split(".")[0]) >= 4 else 21)
    return cfg


def velocity_version(settings: dict) -> tuple[int, ...]:
    return tuple(int(part) for part in re.findall(r"\d+", _settings(settings)["version"])[:3])


def _json(url: str) -> object:
    req = urllib.request.Request(url, headers={"User-Agent": _USER_AGENT})
    with urllib.request.urlopen(req, timeout=60) as resp:
        return json.loads(resp.read().decode("utf-8"))


def velocity_jar(settings: dict) -> Path:
    cfg = _settings(settings)
    dest = shared_cache_root() / "velocity" / f"velocity-{cfg['version']}-{cfg['build']}.jar"
    dest.parent.mkdir(parents=True, exist_ok=True)
    with FileLock(str(dest) + ".lock"):
        if dest.is_file():
            return dest
        meta = _json(f"https://fill.papermc.io/v3/projects/velocity/versions/{cfg['version']}/builds/{cfg['build']}")
        download = meta["downloads"]["server:default"]
        tmp = dest.with_suffix(".tmp")
        req = urllib.request.Request(download["url"], headers={"User-Agent": _USER_AGENT})
        with urllib.request.urlopen(req, timeout=180) as resp, tmp.open("wb") as out:
            shutil.copyfileobj(resp, out)
        with tmp.open("rb") as f:
            got = hashlib.file_digest(f, "sha256").hexdigest()
        if got != download["checksums"]["sha256"].lower():
            tmp.unlink(missing_ok=True)
            raise ValueError(f"Velocity download checksum mismatch: {got}")
        tmp.replace(dest)
        return dest


def login_phase_proxy_jar(settings: dict) -> Path:
    """$AUTOMODPACK_LOGINPHASEPROXY_JAR, a sibling LoginPhaseProxy checkout's build, or the Modrinth release in velocity.loginPhaseProxy."""
    configured = os.environ.get("AUTOMODPACK_LOGINPHASEPROXY_JAR")
    if configured:
        path = Path(configured).expanduser().resolve()
        if not path.is_file():
            raise FileNotFoundError(f"LoginPhaseProxy jar not found: {path}")
        return path
    built = sorted((REPO_ROOT.parent / "LoginPhaseProxy" / "build" / "libs").glob("LoginPhaseProxy-*.jar"), key=lambda p: p.stat().st_mtime)
    if built:
        return built[-1]
    wanted = _settings(settings)["loginPhaseProxy"]
    if wanted == "0.2.0-beta":
        # 0.2.0-beta releases the held login on any packet, so backend login queries miss the client.
        raise FileNotFoundError("LoginPhaseProxy 0.2.0-beta lacks the login gate fix: build a sibling ../LoginPhaseProxy checkout or set $AUTOMODPACK_LOGINPHASEPROXY_JAR")
    versions = _json("https://api.modrinth.com/v2/project/loginphaseproxy/version")
    for version in versions:
        if version.get("version_number") == wanted:
            file = next(f for f in version["files"] if f.get("primary")) if any(f.get("primary") for f in version["files"]) else version["files"][0]
            return _fetch(file["url"], file["hashes"]["sha512"], file["filename"], 180.0)
    raise FileNotFoundError(f"LoginPhaseProxy {wanted} is not on Modrinth")


def modrinth_jar(project: str, *, loader: str, minecraft: str | None = None, version: str | None = None) -> Path | None:
    """The newest ``project`` file for ``loader`` (and ``minecraft``), or the one named ``version``; None when none matches."""
    query = {"loaders": json.dumps([loader])}
    if minecraft is not None:
        query["game_versions"] = json.dumps([minecraft])
    versions = _json(f"https://api.modrinth.com/v2/project/{project}/version?{urllib.parse.urlencode(query)}")
    if version is not None:
        versions = [v for v in versions if v.get("version_number") == version]
    if not versions:
        return None
    file = next((f for f in versions[0]["files"] if f.get("primary")), versions[0]["files"][0])
    return _fetch(file["url"], file["hashes"]["sha512"], file["filename"], 180.0)


def proxy_compatible_forge_jar(minecraft: str) -> Path | None:
    """Proxy Compatible Forge for a NeoForge backend, or None when no release supports ``minecraft``.

    NeoForge sends its own command argument types, which Velocity cannot read without PCF wrapping them."""
    return modrinth_jar("proxy-compatible-forge", loader="neoforge", minecraft=minecraft)


PCF_CONFIG = "[forwarding]\nenabled = false\n"


def plugin_jar(settings: dict) -> Path:
    """The AutoModpack Velocity jar under test: settings velocity.plugin, $AUTOMODPACK_VELOCITY_PLUGIN, or a sibling checkout's build."""
    configured = _settings(settings).get("plugin") or os.environ.get("AUTOMODPACK_VELOCITY_PLUGIN")
    if configured:
        path = Path(configured).expanduser()
        path = path if path.is_absolute() else (REPO_ROOT / path)
        if not path.is_file():
            raise FileNotFoundError(f"AutoModpack Velocity plugin not found: {path}")
        return path.resolve()
    built = sorted((REPO_ROOT.parent / "AutoModpackVelocity" / "build" / "libs").glob("AutoModpackVelocity-*.jar"), key=lambda p: p.stat().st_mtime)
    if not built:
        raise FileNotFoundError("Build AutoModpackVelocity next to this repo, or set AUTOMODPACK_VELOCITY_PLUGIN")
    return built[-1]


class VelocityProxy:
    """Velocity in offline mode in front of loopback backends; ``plugins`` and ``files`` (relative to the proxy dir) add to the stock setup."""

    def __init__(
        self,
        settings: dict,
        proxy_dir: Path,
        servers: dict[str, int],
        *,
        try_order: list[str],
        proxy_toml: str | None = None,
        plugins: tuple[Path, ...] = (),
        files: dict[str, str] | None = None,
        forwarding: str = "none",
        secret: str | None = None,
    ):
        self.settings = settings
        self.plugins = plugins
        self.files = files or {}
        self.forwarding = forwarding
        self.secret = secret or secrets.token_hex(12)
        self.proxy_dir = proxy_dir
        self.servers = servers
        self.try_order = try_order
        self.proxy_toml = proxy_toml
        self.host = "127.0.0.1"
        self._ports = PortReservation(1)
        self.port = self._ports.ports[0]
        self.log_path = proxy_dir.parent / "velocity.log"
        self._proc: ManagedProcess | None = None

    def _prepare(self) -> None:
        plugins = self.proxy_dir / "plugins"
        plugins.mkdir(parents=True, exist_ok=True)
        for jar in (login_phase_proxy_jar(self.settings), plugin_jar(self.settings), *self.plugins):
            shutil.copy2(jar, plugins / jar.name)
        if self.proxy_toml is not None:
            cfg = plugins / "automodpack_velocity" / "proxy.toml"
            cfg.parent.mkdir(parents=True, exist_ok=True)
            cfg.write_text(self.proxy_toml, encoding="utf-8")
        servers = "\n".join(f'{name} = "127.0.0.1:{port}"' for name, port in self.servers.items())
        try_list = ", ".join(json.dumps(name) for name in self.try_order)
        for rel, text in self.files.items():
            path = self.proxy_dir / rel
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_text(text, encoding="utf-8")
        (self.proxy_dir / "forwarding.secret").write_text(self.secret, encoding="utf-8")
        (self.proxy_dir / "velocity.toml").write_text(
            f'''config-version = "2.7"
bind = "127.0.0.1:{self.port}"
motd = "amp-velocity"
show-max-players = 20
online-mode = false
force-key-authentication = false
prevent-client-proxy-connections = false
player-info-forwarding-mode = "{self.forwarding}"
forwarding-secret-file = "forwarding.secret"
announce-forge = false
kick-existing-players = false
ping-passthrough = "DISABLED"

[servers]
{servers}
try = [{try_list}]

[forced-hosts]

[advanced]
compression-threshold = 256
login-ratelimit = 0
connection-timeout = 5000
read-timeout = 30000

[query]
enabled = false
''',
            encoding="utf-8",
        )

    def start(self) -> None:
        self._prepare()
        java_exe = java_bin(self.settings, int(_settings(self.settings)["java"]))
        env = dict(os.environ)
        env.pop("JAVA_TOOL_OPTIONS", None)
        self._ports.release()
        self._proc = ManagedProcess([java_exe, "-Xmx512M", "-Dvelocity.packet-decode-logging=true", "-jar", str(velocity_jar(self.settings))], cwd=self.proxy_dir, env=env, log_path=self.log_path, console=True)
        self._proc.start()

    def command(self, line: str) -> None:
        if self._proc is None:
            raise RuntimeError("Velocity was not started")
        self._proc.send_line(line)

    def wait_ready(self, timeout: float = 120.0) -> None:
        if self._proc is None:
            raise RuntimeError("Velocity was not started")
        self._proc.wait_for_log(r"Done \(", timeout=timeout)

    def wait_for_log(self, pattern: str, timeout: float = 60.0):
        if self._proc is None:
            raise RuntimeError("Velocity was not started")
        return self._proc.wait_for_log(pattern, timeout=timeout)

    def logs(self) -> str:
        return self._proc.tailer.full_text() if self._proc is not None else ""

    def stop(self) -> None:
        self._ports.release()
        if self._proc is not None:
            self._proc.kill(force=True)
            self._proc = None


# --- A raw mcholepunch login, for driving the relay without a Minecraft client ---

_SKIPPED_BITS = {76, 77, 78, 79, 62, 63}
_PAYLOAD_BITS = [bit for bit in range(127, -1, -1) if bit not in _SKIPPED_BITS]
AUTOMODPACK_MARKER = hashlib.sha256(b"automodpack:holepunch-marker").digest()[:10]


def marker_uuid(marker: bytes, nonce: int) -> bytes:
    """Port of mcholepunch's HolepunchMarker.create(marker, 0, nonce)."""
    mask = hashlib.sha256(b"mcholepunch:uuid-mask" + nonce.to_bytes(4, "big")).digest()

    def bit(data: bytes, index: int) -> int:
        return (data[index // 8] >> (7 - index % 8)) & 1

    value = 0
    for index, position in enumerate(_PAYLOAD_BITS):
        if index < 80:
            b = bit(marker, index)
        elif index < 88:
            b = (1 >> (87 - index)) & 1
        elif index < 96:
            b = 0
        else:
            b = (nonce >> (121 - index)) & 1
        if index < 96:
            b ^= bit(mask, index)
        value |= b << position
    value = (value & ~(0xF << 76)) | (4 << 76)
    value = (value & ~(0x3 << 62)) | (0x2 << 62)
    return value.to_bytes(16, "big")


def _varint(value: int) -> bytes:
    out = bytearray()
    while True:
        part = value & 0x7F
        value >>= 7
        out.append(part | (0x80 if value else 0))
        if not value:
            return bytes(out)


def _string(text: str) -> bytes:
    data = text.encode("utf-8")
    return _varint(len(data)) + data


def _frame(payload: bytes) -> bytes:
    return _varint(len(payload)) + payload


def send_marked_login(host: str, port: int, *, marker: bytes, username: str = "amp_probe", protocol: int = 767, timeout: float = 15.0) -> bytes:
    """Sends a handshake and a marked Login Start, then returns whatever arrives before the peer closes."""
    handshake = _frame(b"\x00" + _varint(protocol) + _string(host) + struct.pack(">H", port) + _varint(2))
    login = _frame(b"\x00" + _string(username) + marker_uuid(marker, secrets.randbelow(1 << 26)))
    received = bytearray()
    with socket.create_connection((host, port), timeout=timeout) as sock:
        sock.sendall(handshake + login)
        while True:
            chunk = sock.recv(4096)
            if not chunk:
                return bytes(received)
            received.extend(chunk)
