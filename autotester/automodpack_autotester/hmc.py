"""Native HeadlessMC 3 binary manager, profile cache, and client launcher helpers.

Runs natively on Linux, macOS, and Windows. Local runs need no Docker.
"""
from __future__ import annotations

import hashlib
import json
import os
import platform
import shutil
import stat
import subprocess
import sys
import urllib.request
import uuid
from pathlib import Path

from filelock import FileLock

from .config import Target, shared_cache_root
from .java import fast_jvm_flags

DEFAULT_REPO = "https://github.com/headlesshq/headlessmc"
DEFAULT_REF = "3.0.0-RC9"

_KNOWN_SHA256 = {
    ("3.0.0-RC9", "headlessmc-launcher-linux-x64"): "1f262b3e2f35569e437635bb958ab766da70e4619530b46f23cbc69dea85c318",
    ("3.0.0-RC9", "headlessmc-launcher-linux-arm64"): "7e83c6555a072820592f312476a45a35369391df0e63092fc6b5a41f8d06fecf",
    ("3.0.0-RC9", "headlessmc-launcher-macos-arm64"): "419cc239a4313b7f8751206f1046e266f61e6b1bfb8bd195e972e710dd5ff377",
    ("3.0.0-RC9", "headlessmc-launcher-macos-x64"): "43303c41536997d0d718c81028b2c2220bc39a15e2d3de27e12d6d9c3eb3b323",
    ("3.0.0-RC9", "headlessmc-launcher-windows-x64.exe"): "2fd8cbc407c70fc32c4737affbda7578806d83a82e27b1e35da5792aabc3dbb7",
}


def hmc_asset_name(system: str | None = None, machine: str | None = None) -> str:
    sys_name = (system or sys.platform).lower()
    arch = (machine or platform.machine()).lower()
    hmc_arch = "arm64" if arch in ("aarch64", "arm64") else "x64"
    if sys_name.startswith("win"):
        return f"headlessmc-launcher-windows-{hmc_arch}.exe"
    if sys_name == "darwin":
        return f"headlessmc-launcher-macos-{hmc_arch}"
    return f"headlessmc-launcher-linux-{hmc_arch}"


def ensure_hmc_binary(settings: dict) -> Path:
    """Return path to the native HeadlessMC 3 binary, downloading it once into the shared cache."""
    hmc_cfg = settings.get("headlessmc") or {}
    if sys.platform.startswith("win"):
        override = (settings.get("windows") or {}).get("headlessmc", {}).get("path")
        if override and Path(str(override)).is_file():
            return Path(str(override))
    repo = str(hmc_cfg.get("repo", DEFAULT_REPO)).rstrip("/").removesuffix(".git")
    ref = str(hmc_cfg.get("ref", DEFAULT_REF))
    asset = hmc_asset_name()
    cache_dir = shared_cache_root() / "hmc-bin" / ref
    cache_dir.mkdir(parents=True, exist_ok=True)
    binary = cache_dir / asset
    with FileLock(str(binary) + ".lock"):
        if binary.is_file() and binary.stat().st_size > 0:
            return binary
        url = f"{repo}/releases/download/{ref}/{asset}"
        tmp = binary.with_suffix(".tmp")
        with urllib.request.urlopen(url, timeout=180) as resp, tmp.open("wb") as out:
            shutil.copyfileobj(resp, out)
        expected = _KNOWN_SHA256.get((ref, asset))
        if expected:
            got = hashlib.file_digest(tmp.open("rb"), "sha256").hexdigest()
            if got != expected:
                tmp.unlink(missing_ok=True)
                raise ValueError(f"SHA-256 mismatch for {url}: expected {expected}, got {got}")
        if not sys.platform.startswith("win"):
            tmp.chmod(tmp.stat().st_mode | stat.S_IXUSR | stat.S_IXGRP | stat.S_IXOTH)
        tmp.replace(binary)
        return binary


def hmc_build(target: Target) -> str | None:
    if target.loader == "fabric":
        return target.fabric_loader
    if target.loader == "forge":
        return target.forge_version
    if target.loader == "neoforge":
        version = target.neoforge_version
        if not version:
            return None
        mc = target.minecraft
        if version.startswith(mc + "."):
            return version[len(mc) + 1 :]
        if f"1.{version}".startswith(mc + "."):
            return version[len(mc) - 1 :]
        return version
    return None


def profile_args(target: Target) -> list[str]:
    args = [target.loader, target.minecraft]
    build = hmc_build(target)
    if build:
        args.append(build)
    return args


def target_hmc_cache(target: Target) -> Path:
    return shared_cache_root() / "hmc" / target.id


def hmc_config_text(mc_cache: str, game_dir: str, java_home: str, *, xvfb_check: bool = False) -> str:
    props = {
        "hmc.files.mc": mc_cache.replace("\\", "/"),
        "hmc.files.game": game_dir.replace("\\", "/"),
        "hmc.files.game-for-each-version": "false",
        "hmc.java.download": "false",
        "hmc.java.versions": java_home.replace("\\", "/"),
        "hmc.launcher.crash-report-watcher": "true",
        "hmc.jline.enabled": "false",
        "hmc.xvfb.check": "true" if xvfb_check else "false",
    }
    return "".join(f"{k}={v}\n" for k, v in props.items())


def write_hmc_config(
    config_root: Path,
    mc_cache: Path,
    game_dir: Path,
    java_home: Path,
    *,
    xvfb_check: bool = False,
) -> None:
    cfg_dir = config_root / "headlessmc"
    cfg_dir.mkdir(parents=True, exist_ok=True)
    (cfg_dir / "config.properties").write_text(
        hmc_config_text(mc_cache.as_posix(), game_dir.as_posix(), java_home.as_posix(), xvfb_check=xvfb_check),
        encoding="utf-8",
    )


def offline_identity(name: str) -> tuple[str, str]:
    player_name = f"amp_{name}"[:16]
    return player_name, str(uuid.uuid3(uuid.NAMESPACE_DNS, f"OfflinePlayer:{player_name}"))


def seed_options_text(gui_scale: int | None = None) -> str:
    extra = f"guiScale:{gui_scale}\n" if gui_scale is not None else ""
    return f"onboardAccessibility:false\nskipMultiplayerWarning:true\n{extra}"


def offline_account_files(username: str, user_uuid: str) -> dict[str, str]:
    """HeadlessMC 3 offline account store, relative to its data dir; the launch uses the last selected account."""
    account = {"provider": "offline", "name": username, "uuid": user_uuid, "token": "", "type": "msa", "xuid": ""}
    return {
        ".auth/offline/.accounts.json": json.dumps({"accounts": {username: account}, "version": 0}),
        ".auth/last/.accounts.json": json.dumps({"accounts": {"latest": [{"provider": "offline", "name": username}]}, "version": 0}),
    }


def hmc_data_dir(config_root: Path) -> Path:
    if sys.platform.startswith("win"):
        return config_root / "headlessmc"
    return config_root / ".local" / "share" / "headlessmc"


def seed_offline_account(config_root: Path, username: str, user_uuid: str) -> None:
    for rel, text in offline_account_files(username, user_uuid).items():
        path = hmc_data_dir(config_root) / rel
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(text, encoding="utf-8")


def seed_fml_toml_text(target: Target) -> str | None:
    return "earlyWindowControl = false\n" if target.has_early_window else None


def seed_fml_toml(game_dir: Path, target: Target) -> None:
    """Prevent Forge/NeoForge earlyWindowControl crashes in headless runs on all OSes."""
    text = seed_fml_toml_text(target)
    if text is None:
        return
    cfg = game_dir / "config" / "fml.toml"
    if cfg.is_file():
        return
    cfg.parent.mkdir(parents=True, exist_ok=True)
    cfg.write_text(text, encoding="utf-8")


def client_jvm_args(
    settings: dict,
    memory: str,
    game_dir: str,
    token: str,
    *,
    fast_timers: bool,
    render: bool,
    extra_jvm_args: list[str] | None = None,
) -> list[str]:
    game_dir_posix = game_dir.replace("\\", "/")
    return [
        *fast_jvm_flags(settings, memory),
        f"-Dautomodpack.autotest.gamedir={game_dir_posix}",
        f"-Dautomodpack.autotest.token={token}",
        "-Dautomodpack.autotest.port=0",
        f"-Dautomodpack.autotest.fastTimers={'true' if fast_timers else 'false'}",
        f"-Dautomodpack.autotest.render={'true' if render else 'false'}",
        "-Dcom.mojang.text2speech=false",
        "-Djava.awt.headless=true",
        # Forge 1.18.2 and 1.19.2 read IPv6 LAN announcements (a parallel 1.20.1 server sends them) on a thread that leaving
        # the multiplayer screen interrupts; loading a Guava class there makes Java close that jar and breaks the next join.
        "-Djava.net.preferIPv4Stack=true",
        "-Dmcholepunch.debug=true",
        *(extra_jvm_args or []),
    ]


def hmc_launch_argv(
    hmc_bin: str,
    target: Target,
    jvm_args: list[str],
    *,
    render: bool,
    width: int,
    height: int,
) -> list[str]:
    return [
        hmc_bin,
        "launch",
        *profile_args(target),
        *([] if render else ["-lwjgl"]),
        "--jvm",
        " ".join(jvm_args),
        "--resolution",
        f"{width}x{height}",
    ]


def hmc_env(mc_cache: Path, java_home: Path, config_root: Path) -> dict[str, str]:
    env = dict(os.environ)
    env.pop("JAVA_TOOL_OPTIONS", None)
    env["HMC_HOME"] = str(mc_cache)
    env["JAVA_HOME"] = str(java_home)
    env["AUTOMODPACK_DATA_ROOT"] = "automodpack"
    if sys.platform.startswith("win"):
        env["APPDATA"] = str(config_root)
        env["PATH"] = f"{java_home / 'bin'};{env.get('PATH', '')}"
    else:
        env["XDG_CONFIG_HOME"] = str(config_root)
        env["HOME"] = str(config_root)
        env["XDG_DATA_HOME"] = str(config_root / ".local" / "share")
        # HeadlessMC rewrites natives in its cache on every launch, so parallel clients sharing one crash on 1.18.2.
        env["XDG_CACHE_HOME"] = str(config_root / ".cache")
        env["LANG"] = "C.UTF-8"
        env["LC_ALL"] = "C.UTF-8"
        # A client must never reach the user's desktop or clipboard: xvfb-run sets its own DISPLAY, and SDL (26.3+)
        # would still pick the real Wayland session over it.
        env.pop("DISPLAY", None)
        env.pop("WAYLAND_DISPLAY", None)
        env["SDL_VIDEO_DRIVER"] = "x11"
        env["PATH"] = f"{java_home / 'bin'}:{env.get('PATH', '')}"
    return env


def ensure_profile_prepared(target: Target, settings: dict, java_home: Path, timeout: float = 300.0) -> Path:
    """Install the HeadlessMC profile for ``target`` once under a per-target FileLock."""
    mc_cache = target_hmc_cache(target)
    mc_cache.mkdir(parents=True, exist_ok=True)
    receipt = mc_cache / "prepared-profile.json"
    identity = {"target": target.id, "loader": target.loader, "minecraft": target.minecraft, "build": hmc_build(target)}
    with FileLock(str(mc_cache) + ".lock"):
        if receipt.is_file():
            try:
                if json.loads(receipt.read_text(encoding="utf-8")) == identity and (mc_cache / "versions").is_dir():
                    ensure_asset_index(mc_cache, target.minecraft)
                    return mc_cache
            except (OSError, json.JSONDecodeError):
                pass
        hmc_bin = ensure_hmc_binary(settings)
        prep_cfg = mc_cache / ".prep-config"
        write_hmc_config(prep_cfg, mc_cache, mc_cache / ".prep-game", java_home)
        env = hmc_env(mc_cache, java_home, prep_cfg)
        argv = [str(hmc_bin), "version", "install", *profile_args(target)]
        res = subprocess.run(argv, cwd=str(mc_cache), env=env, capture_output=True, text=True, timeout=timeout)
        if res.returncode != 0:
            raise RuntimeError(f"HeadlessMC install failed for {target.id} (code={res.returncode}):\n{res.stdout}\n{res.stderr}")
        ensure_asset_index(mc_cache, target.minecraft)
        receipt.write_text(json.dumps(identity, indent=2), encoding="utf-8")
        return mc_cache


def ensure_asset_index(mc_cache: Path, minecraft: str) -> None:
    """Place the verified asset index before any launch: HeadlessMC fetches it inside `launch` and parses whatever file exists, so parallel first launches read each other's half-written index."""
    meta = json.loads((mc_cache / "versions" / minecraft / f"{minecraft}.json").read_text(encoding="utf-8"))["assetIndex"]
    index = mc_cache / "assets" / "indexes" / f"{meta['id']}.json"
    if index.is_file() and hashlib.sha1(index.read_bytes()).hexdigest() == meta["sha1"]:
        return
    with urllib.request.urlopen(meta["url"], timeout=180) as resp:
        data = resp.read()
    got = hashlib.sha1(data).hexdigest()
    if got != meta["sha1"]:
        raise ValueError(f"SHA-1 mismatch for {meta['url']}: expected {meta['sha1']}, got {got}")
    index.parent.mkdir(parents=True, exist_ok=True)
    tmp = index.with_suffix(".tmp")
    tmp.write_bytes(data)
    tmp.replace(index)
