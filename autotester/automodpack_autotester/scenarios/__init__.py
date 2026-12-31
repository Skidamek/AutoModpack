"""Typed Python scenario registry and shared AutoModpack flow helpers."""
from __future__ import annotations

import re
import time
from dataclasses import dataclass
from typing import Callable

from ..bridge import BridgeClient, Selector
from ..config import Target
from ..harness import TestCase
from ..provider import Capabilities


def minecraft_version(target: Target) -> tuple[int, ...]:
    return tuple(int(part) for part in re.findall(r"\d+", target.minecraft)[:3])


_GENERATE_OUTCOME = re.compile(r"\[Rcon: (PUBLISHED|NO_CHANGES|FAILED)")


def rcon_generate(case: TestCase, *, timeout: float = 120.0, notes: str | None = None) -> None:
    """Runs `automodpack generate` over RCON and waits for this run's outcome line, not an earlier generate's.

    The command returns before the pack is built, and the server refuses logins while it builds."""
    seen = len(_GENERATE_OUTCOME.findall(case.server.logs(tail=1_000_000)))
    command = "automodpack generate" if notes is None else f"automodpack generate notes {notes}"
    result = case.server.rcon(command)
    assert result.returncode == 0, f"RCON generate failed: {result.output}"
    deadline = time.monotonic() + timeout
    while len(_GENERATE_OUTCOME.findall(case.server.logs(tail=1_000_000))) <= seen:
        if time.monotonic() > deadline:
            raise TimeoutError(f"automodpack generate reported no outcome within {timeout:.0f}s\n--- log tail ---\n{case.server.logs(50)}")
        time.sleep(0.05)

@dataclass(frozen=True)
class ScenarioSpec:
    id: str
    fn: Callable[[TestCase], None]
    description: str
    groups: tuple[str, ...] = ()
    requires_windows_ntfs: bool = False
    loaders: tuple[str, ...] = ()
    targets: tuple[str, ...] = ()
    min_minecraft: tuple[int, ...] = ()

    def matches_target(self, target: Target) -> bool:
        if self.loaders and target.loader not in self.loaders:
            return False
        if self.min_minecraft and minecraft_version(target) < self.min_minecraft:
            return False
        if self.targets and target.id not in self.targets:
            return False
        return True

    def skip_reason(self, caps: Capabilities) -> str | None:
        if self.requires_windows_ntfs and not caps.native_windows_ntfs:
            return f"requires native Windows NTFS (current provider: {caps.name}/{caps.os_family})"
        return None


REGISTRY: dict[str, ScenarioSpec] = {}


def scenario(
    scenario_id: str,
    *,
    description: str,
    groups: tuple[str, ...] = (),
    requires_windows_ntfs: bool = False,
    loaders: tuple[str, ...] = (),
    targets: tuple[str, ...] = (),
    min_minecraft: tuple[int, ...] = (),
):
    def _wrap(fn: Callable[[TestCase], None]) -> Callable[[TestCase], None]:
        REGISTRY[scenario_id] = ScenarioSpec(
            id=scenario_id,
            fn=fn,
            description=description,
            groups=groups,
            requires_windows_ntfs=requires_windows_ntfs,
            loaders=loaders,
            targets=targets,
            min_minecraft=min_minecraft,
        )
        return fn

    return _wrap


def resolve_scenarios(selection: str) -> list[ScenarioSpec]:
    """Resolve comma-separated scenario IDs, group names (e.g. 'transport'), or 'all'."""
    _load_all()
    if selection.strip().lower() == "all":
        return list(REGISTRY.values())
    chosen: list[ScenarioSpec] = []
    seen: set[str] = set()
    for token in (t.strip() for t in selection.split(",") if t.strip()):
        if token in REGISTRY:
            if token not in seen:
                chosen.append(REGISTRY[token])
                seen.add(token)
            continue
        group_matches = [spec for spec in REGISTRY.values() if token in spec.groups]
        if group_matches:
            for spec in group_matches:
                if spec.id not in seen:
                    chosen.append(spec)
                    seen.add(spec.id)
            continue
        raise KeyError(f"Unknown scenario or group: {token!r} (available: {', '.join(sorted(REGISTRY))})")
    return chosen


def list_scenarios() -> list[ScenarioSpec]:
    _load_all()
    return list(REGISTRY.values())


def _load_all() -> None:
    from . import atlas, characterize, compat, edge, faults, gate, groups, hotwire, interop, offline, release, self_update, transfer, transport, upgrade, velocity  # noqa: F401


# --- Shared AutoModpack UI / sync flow helpers ---

_FINGERPRINT_RE = re.compile(r"AutoModpack host certificate fingerprint:\s*([0-9a-fA-F]{64})")


def wait_for_tls_fingerprint(case: TestCase, timeout: float = 90.0, server=None) -> str:
    match = (server or case.server).wait_for_log(_FINGERPRINT_RE.pattern, timeout=timeout)
    return match.group(1).lower()


def _has_button(gui: dict, key: str) -> bool:
    return any(key in ({b.get("key")} | set(b.get("keys") or ())) for b in (gui.get("buttons") or ()))


def accept_certificate_and_confirm(case: TestCase, bridge: BridgeClient, *, check_layout: bool = True, timeout: float = 60.0, fingerprint: str | None = None, allow_new_origin: bool = False) -> None:
    """Walk through FingerprintVerificationScreen, UpdatePreviewScreen, and PackConfirmScreen, up to a world or a restart prompt.

    ``fingerprint`` defaults to the case server's; ``allow_new_origin`` also allows an installed pack served from a new address.
    """
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        st = bridge.state()
        name = st.get("screenName") or ""
        if st.get("inWorld") or name == "Restart":
            return
        if allow_new_origin and _has_button(bridge.gui(), "automodpack.originChange.allow"):
            bridge.click(Selector(role="button", key="automodpack.originChange.allow", enabled=True), timeout=10.0)
            allow_new_origin = False  # One answer: the prompt can still be listed for a frame after the click.
            bridge.wait_until(lambda g: not _has_button(g, "automodpack.originChange.allow"), timeout=20.0, desc="leave the new-address prompt")
            continue
        if name == "FingerprintVerificationScreen":
            if check_layout:
                bridge.assert_layout_clean()
            if fingerprint is None:
                fingerprint = wait_for_tls_fingerprint(case, timeout=30.0)
            bridge.type_text(Selector(role="textfield"), fingerprint, timeout=10.0)
            bridge.click(Selector(role="button", key="automodpack.validation.verify", enabled=True), timeout=10.0)
            bridge.wait_until(lambda s: s.get("screenName") != "FingerprintVerificationScreen", timeout=20.0, use_gui=False, desc="leave FingerprintVerificationScreen")
            continue
        if name == "UpdatePreviewScreen":
            if check_layout:
                bridge.assert_layout_clean()
            for label in ("continue", "update", "apply"):
                g = bridge.gui()
                if any(label in str(b.get("text", "")).lower() and b.get("enabled") for b in (g.get("buttons") or ())):
                    bridge.click(Selector(role="button", text=label, enabled=True), timeout=10.0)
                    break
            time.sleep(0.1)
            continue
        if name == "PackConfirmScreen":
            if check_layout:
                bridge.assert_layout_clean()
            for key in ("automodpack.firstConnect.download", "automodpack.update.apply", "automodpack.confirm"):
                g = bridge.gui()
                if any(key in ({b.get("key")} | set(b.get("keys") or ())) for b in (g.get("buttons") or ())):
                    bridge.click(Selector(role="button", key=key, enabled=True), timeout=20.0)
                    return
            for label in ("download", "update", "apply", "continue"):
                g = bridge.gui()
                if any(label in str(b.get("text", "")).lower() for b in (g.get("buttons") or ())):
                    bridge.click(Selector(role="button", text=label, enabled=True), timeout=20.0)
                    return
        time.sleep(0.05)
    raise TimeoutError(f"Did not complete cert/confirm screens within {timeout}s; last screen={bridge.state().get('screenName')!r}")


def wait_for_client_file(client, rel_path: str, *, expected_text: str | None = None, timeout: float = 120.0) -> None:
    """Wait for a synced file inside ``client``'s game dir (works on both local OS and remote Windows VM)."""
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        text = client.read_game_file(rel_path)
        if text is not None:
            if expected_text is None or text == expected_text:
                return
        time.sleep(0.1)
    raise TimeoutError(f"Client file {rel_path!r} did not appear with expected content within {timeout}s")


def wait_for_client_file_gone(client, rel_path: str, *, timeout: float = 30.0) -> None:
    deadline = time.monotonic() + timeout
    while client.game_file_exists(rel_path):
        if time.monotonic() >= deadline:
            raise TimeoutError(f"Client file {rel_path!r} was not removed within {timeout}s")
        time.sleep(0.1)


def start_through_restart(case: TestCase, client, *, attempts: int = 3) -> tuple[BridgeClient, list[str]]:
    """Boot the client, retrying when AutoModpack's auto-restart exits the JVM early.

    Returns the ready bridge plus the log of every boot that ended in an early exit.
    """
    completed_logs: list[str] = []
    for attempt in range(attempts):
        client.start(fast_timers=case.fast_timers)
        try:
            return client.wait_ready(timeout=float(case.settings["timeouts"]["clientStartSeconds"])), completed_logs
        except RuntimeError as error:
            if "exited early" not in str(error) or attempt == attempts - 1:
                raise
            completed_logs.append(client.game_log())
    raise AssertionError("unreachable")


UPDATE_JOURNAL_REL = "automodpack/client/update-transaction.json"


def wait_for_update_journal_settled(client, *, timeout: float = 120.0, stable_seconds: float = 0.0) -> None:
    """Wait until AutoModpack's update journal is gone, optionally for a stable window."""
    deadline = time.monotonic() + timeout
    absent_since: float | None = None
    while time.monotonic() < deadline:
        if client.game_file_exists(UPDATE_JOURNAL_REL):
            absent_since = None
        else:
            absent_since = absent_since if absent_since is not None else time.monotonic()
            if time.monotonic() - absent_since >= stable_seconds:
                return
        time.sleep(0.05)
    raise TimeoutError(f"the update journal {UPDATE_JOURNAL_REL!r} did not settle within {timeout}s")
