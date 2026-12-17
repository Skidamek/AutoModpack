"""Unit tests for the KVM/QEMU Windows VM provider and Windows guest agent."""
from __future__ import annotations

import base64
import json
import socket
import threading
from pathlib import Path

import pytest

from automodpack_autotester.config import Target
from automodpack_autotester.windows_agent import GuestAgentState
from automodpack_autotester.windows_client import WindowsVmClient
from automodpack_autotester.windows_qemu import WindowsVmConfig, build_qemu_argv
from automodpack_autotester.windows_session import SharedVmSession
from automodpack_autotester.windows_vm import WindowsVmProvider
from automodpack_autotester import windows_warm


def test_guest_agent_file_ops_and_exclusive_lock_lifecycle(tmp_path: Path):
    agent = GuestAgentState(tmp_path)
    assert agent.handle({"op": "ping"})["ok"] is True

    target = tmp_path / "game" / "mods" / "sample.jar"
    write = agent.handle({"op": "write_file", "path": str(target), "contentB64": base64.b64encode(b"hello-ntfs").decode("ascii")})
    assert write["ok"] is True and write["bytes"] == 10

    read = agent.handle({"op": "read_file", "path": str(target)})
    assert base64.b64decode(read["contentB64"]) == b"hello-ntfs"

    lock = agent.handle({"op": "hold_file_lock", "path": str(target)})
    assert lock["ok"] is True and lock["lockId"]
    rel = agent.handle({"op": "release_file_lock", "lockId": lock["lockId"]})
    assert rel["ok"] is True and rel["released"] is True


def test_guest_agent_bridge_call_proxy(tmp_path: Path):
    srv = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    srv.bind(("127.0.0.1", 0))
    srv.listen(2)
    port = srv.getsockname()[1]

    def _bridge():
        conn, _ = srv.accept()
        with conn, conn.makefile("r", encoding="utf-8") as r, conn.makefile("w", encoding="utf-8") as w:
            req = json.loads(r.readline())
            w.write(json.dumps({"id": req["id"], "ok": True, "echo": req["op"]}) + "\n")
            w.flush()
        srv.close()

    t = threading.Thread(target=_bridge, daemon=True)
    t.start()

    agent = GuestAgentState(tmp_path)
    res = agent.handle({"op": "bridge_call", "port": port, "payload": {"id": 7, "token": "t", "op": "ping"}})
    assert res["ok"] is True
    assert res["response"]["id"] == 7
    assert res["response"]["echo"] == "ping"
    t.join(timeout=3)


def _cfg(tmp_path: Path) -> WindowsVmConfig:
    return WindowsVmConfig.from_settings({"windowsVm": {"dir": str(tmp_path)}})


def test_qemu_argv_uses_kvm_snapshot_and_ephemeral_overlay(tmp_path: Path):
    cfg = _cfg(tmp_path)
    argv = build_qemu_argv(cfg, host_agent_port=29450, qmp_socket=tmp_path / "qmp.sock", tpm_socket=tmp_path / "swtpm.sock")
    assert "-enable-kvm" in argv
    assert "-snapshot" in argv
    assert "-tpmdev" in argv
    assert any("hostfwd=tcp:127.0.0.1:29450-:19450" in a for a in argv)

    snap_argv = build_qemu_argv(cfg, host_agent_port=29450, qmp_socket=tmp_path / "qmp.sock", tpm_socket=tmp_path / "swtpm.sock", ephemeral=False)
    assert "-snapshot" not in snap_argv

    provider = WindowsVmProvider({"windowsVm": {"dir": str(tmp_path)}})
    assert provider.capabilities.native_windows_ntfs is True
    assert provider.capabilities.os_family == "windows"
    assert provider.capabilities.rendered_ui is False


def test_windows_client_remove_game_file_moves_read_only_files_to_trash(tmp_path: Path):
    calls: list[tuple[str, dict]] = []

    class FakeAgent:
        def call(self, op: str, **params):
            calls.append((op, params))
            if op == "spawn":
                return {"ok": True, "pid": 7, "logPath": r"C:\amp\work\case-default\rm.stdout.log"}
            if op == "proc_status":
                return {"ok": True, "alive": False, "returncode": 0}
            raise AssertionError(f"unexpected agent op {op!r}")

    class FakeSession:
        def agent(self) -> FakeAgent:
            return FakeAgent()

    target = Target(id="1.21.11-fabric", minecraft="1.21.11", loader="fabric", java=21)
    client = WindowsVmClient("default", target, {}, tmp_path / "case" / "clients" / "default", tmp_path / "artifact.jar", FakeSession())
    rel = "automodpack/client/active/config/amp-drift.cfg"
    client.remove_game_file(rel)

    assert [op for op, _ in calls] == ["spawn", "proc_status"]
    argv = calls[0][1]["argv"]
    assert argv[:4] == ["powershell", "-NoProfile", "-NonInteractive", "-Command"]
    script = argv[4]
    assert r"C:\amp\work\case-default\game\automodpack\client\active\config\amp-drift.cfg" in script
    assert r"C:\amp\work\case-default\trash" in script
    assert "IsReadOnly = $false" not in script
    assert "Move-Item -LiteralPath $p -Destination $dest" in script
    assert "Remove-Item -LiteralPath $p -Force" in script


def test_warm_snapshot_is_stale_once_golden_image_or_vm_shape_changes(tmp_path: Path, monkeypatch: pytest.MonkeyPatch):
    class _Version:
        stdout = "QEMU emulator version 11.1.4\n"

    monkeypatch.setattr(windows_warm.subprocess, "run", lambda *a, **k: _Version())
    cfg = _cfg(tmp_path)
    cfg.golden_disk.write_bytes(b"golden")
    warm = windows_warm.WarmSnapshot(cfg)
    warm.disk.write_bytes(b"overlay")
    warm.state.write_bytes(b"ram")
    warm.meta.write_text(json.dumps(warm._fingerprint()), encoding="utf-8")
    assert warm._valid(warm._fingerprint())

    cfg.golden_disk.write_bytes(b"re-imaged golden")
    assert not warm._valid(warm._fingerprint())

    warm.meta.write_text(json.dumps(warm._fingerprint()), encoding="utf-8")
    bigger = windows_warm.WarmSnapshot(WindowsVmConfig.from_settings({"windowsVm": {"dir": str(tmp_path), "memory": "8G"}}))
    assert not bigger._valid(bigger._fingerprint())

    warm.state.unlink()
    assert not warm._valid(warm._fingerprint())


def test_prepared_targets_belong_to_one_vm_session(tmp_path: Path):
    cfg = _cfg(tmp_path)
    first = SharedVmSession(cfg)
    second = SharedVmSession(cfg)

    assert first.target_prepared("26.1-fabric") is False
    first.mark_target_prepared("26.1-fabric")

    assert first.target_prepared("26.1-fabric") is True
    assert second.target_prepared("26.1-fabric") is False


def test_windows_provider_gives_each_case_its_own_session(tmp_path: Path):
    provider = WindowsVmProvider({"windowsVm": {"dir": str(tmp_path)}})
    target = Target(id="26.1-fabric", minecraft="26.1", loader="fabric", java=21)
    jar = tmp_path / "artifact.jar"
    a1 = provider.create_client("a1", target, {}, tmp_path / "case-a" / "clients" / "a1", jar)
    a2 = provider.create_client("a2", target, {}, tmp_path / "case-a" / "clients" / "a2", jar)
    b = provider.create_client("b", target, {}, tmp_path / "case-b" / "clients" / "b", jar)
    assert a1._session is a2._session
    assert b._session is not a1._session

    provider.case_finished(tmp_path / "case-a")
    again = provider.create_client("a3", target, {}, tmp_path / "case-a" / "clients" / "a3", jar)
    assert again._session is not a1._session
    assert provider.create_client("b2", target, {}, tmp_path / "case-b" / "clients" / "b2", jar)._session is b._session


class _CaptureAgent:
    def __init__(self, *, jcmd_exists: bool = True):
        self.jcmd_exists = jcmd_exists
        self.spawn_argv: list[list[str]] = []
        self.logs: dict[str, str] = {}

    def call(self, op: str, **params):
        if op == "ping":
            return {"ok": True}
        if op == "file_exists":
            return {"ok": True, "exists": self.jcmd_exists}
        if op == "spawn":
            argv = params["argv"]
            self.spawn_argv.append(argv)
            log_path = rf"{params['cwd']}\{params['id']}.stdout.log"
            if argv[0].endswith("jcmd.exe"):
                self.logs[log_path] = '"main" #1 prio=5 waiting\n'
            elif argv[0] == "powershell" and "jstack.exe" in argv[-1]:
                self.logs[log_path] = "jstack thread dump\n"
            else:
                self.logs[log_path] = "free MiB: 1234 of 6144\n"
            return {"ok": True, "logPath": log_path}
        if op == "proc_status":
            return {"ok": True, "alive": False, "returncode": 0}
        if op == "read_file":
            return {"ok": True, "contentB64": base64.b64encode(self.logs[params["path"]].encode("ascii")).decode("ascii")}
        raise AssertionError(f"unexpected agent op {op!r}")


def _diagnostic_client(tmp_path: Path, raw_agent, diag_agent) -> WindowsVmClient:
    class FakeSession:
        def agent(self):
            return raw_agent

    target = Target(id="1.21.11-fabric", minecraft="1.21.11", loader="fabric", java=21)
    case_dir = tmp_path / "case"
    case_dir.mkdir(parents=True, exist_ok=True)
    client = WindowsVmClient("default", target, {}, case_dir / "clients" / "default", tmp_path / "artifact.jar", FakeSession())
    client._diagnostic_agent = lambda raw: diag_agent
    return client


def test_windows_client_timeout_captures_thread_dump_and_process_snapshot(tmp_path: Path):
    class TimeoutAgent:
        def call(self, op, **params):
            raise TimeoutError("timed out")

    diag = _CaptureAgent()
    client = _diagnostic_client(tmp_path, TimeoutAgent(), diag)
    with pytest.raises(TimeoutError, match="timed out"):
        client._agent().call("ping")

    case_dir = tmp_path / "case"
    assert '"main" #1' in (case_dir / "client-default-timeout-thread-dump.log").read_text(encoding="utf-8")
    assert "free MiB: 1234 of 6144" in (case_dir / "client-default-timeout-processes.log").read_text(encoding="utf-8")
    assert diag.spawn_argv[0] == [r"C:\jdk21\bin\jcmd.exe", "0", "Thread.print"]
    snapshot_script = diag.spawn_argv[1][-1]
    assert "Get-Process | Sort-Object CPU -Descending | Select-Object -First 15 Name, Id, CPU, WorkingSet64" in snapshot_script
    assert "FreePhysicalMemory" in snapshot_script

    with pytest.raises(TimeoutError, match="timed out"):
        client._agent().call("ping")
    assert len(diag.spawn_argv) == 2


def test_windows_client_bridge_call_timeout_uses_jstack_fallback(tmp_path: Path):
    class TimeoutAgent:
        def call(self, op, **params):
            raise RuntimeError("Windows guest agent 'bridge_call' failed: timed out")

    diag = _CaptureAgent(jcmd_exists=False)
    client = _diagnostic_client(tmp_path, TimeoutAgent(), diag)
    with pytest.raises(RuntimeError, match="bridge_call.*timed out"):
        client._agent().call("bridge_call", port=1, payload={}, timeout=1.0)

    assert len(diag.spawn_argv) == 2
    assert r"C:\jdk21\bin\jstack.exe" in diag.spawn_argv[0][-1]
    assert "Get-Process java" in diag.spawn_argv[0][-1]
    assert (tmp_path / "case" / "client-default-timeout-thread-dump.log").is_file()


def test_windows_client_timeout_diagnostics_never_mask_original_error(tmp_path: Path, capsys):
    class TimeoutAgent:
        def call(self, op, **params):
            raise TimeoutError("timed out")

    class DeadDiagnosticsAgent:
        def call(self, op, **params):
            raise TimeoutError("agent dead")

    client = _diagnostic_client(tmp_path, TimeoutAgent(), DeadDiagnosticsAgent())
    with pytest.raises(TimeoutError, match="^timed out$"):
        client._agent().call("ping")
    assert "timeout diagnostics failed" in capsys.readouterr().out


def test_run_scenario_notifies_provider_case_hooks(tmp_path: Path):
    from automodpack_autotester.harness import run_scenario_fn

    events: list[str] = []

    class HookProvider:
        capabilities = None

        def case_finished(self, case_dir: Path) -> None:
            events.append(f"finished {case_dir.parent == tmp_path}")

    target = Target(id="26.1-fabric", minecraft="26.1", loader="fabric", java=21)
    result = run_scenario_fn(
        lambda case: events.append("ran"),
        target=target,
        scenario_id="hook-test",
        provider=HookProvider(),
        settings={},
        artifact=tmp_path / "artifact.jar",
        out_dir=tmp_path,
        prune_passed=False,
    )
    assert result.ok is True
    assert events == ["ran", "finished True"]
