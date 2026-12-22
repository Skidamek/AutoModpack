"""Windows guest Minecraft client driven through the guest agent (spawn, files, NTFS primitives)."""
from __future__ import annotations

import base64
import json
import secrets
import threading
import time
from pathlib import Path
from typing import Any, Callable

from .bridge import BridgeClient, BRIDGE_STATE_REL
from .config import Target
from .hmc import (
    client_jvm_args,
    hmc_config_text,
    hmc_launch_argv,
    offline_account_files,
    offline_identity,
    profile_args,
    seed_fml_toml_text,
    seed_options_text,
)
from .windows_agent_client import AgentRpcClient, VmBridgeClient
from .windows_session import SharedVmSession

_GUEST_PREP_LOCK = threading.Lock()


class _DiagnosingAgent:
    """Delegates to the guest agent and captures guest evidence when a call times out."""

    def __init__(self, raw: AgentRpcClient, client: "WindowsVmClient"):
        self.raw = raw
        self._client = client

    def call(self, op: str, **params: Any) -> dict[str, Any]:
        try:
            return self.raw.call(op, **params)
        except Exception as e:
            if isinstance(e, TimeoutError) or (op == "bridge_call" and "timed out" in str(e).lower()):
                self._client._capture_timeout_diagnostics(self.raw)
            raise


class WindowsVmClient:
    """Runs a real Windows Minecraft client inside the provider's shared KVM Windows VM."""

    def __init__(self, name: str, target: Target, settings: dict, client_root: Path, artifact: Path, session: SharedVmSession):
        self.name = name
        self.target = target
        self.settings = settings
        self.client_root = client_root
        self.game_dir = client_root / "game"
        self.artifact = artifact
        self._session = session
        self.token = secrets.token_hex(16)
        self.bridge: BridgeClient | None = None
        case_tag = f"{client_root.parent.parent.name}-{name}"
        self._proc_base = f"{case_tag}-{secrets.token_hex(2)}"
        self._proc_id = self._proc_base
        self._launch_ids: list[str] = []
        self._guest_case_dir = rf"C:\amp\work\{case_tag}"
        self._guest_game_dir = rf"{self._guest_case_dir}\game"
        self._guest_appdata = rf"{self._guest_case_dir}\appdata"
        self._guest_hmc_cache = rf"C:\amp\hmc-cache\{target.id}"
        self._guest_java_home = rf"C:\jdk{target.java}"
        self._diagnosing_agent: _DiagnosingAgent | None = None
        self._timeout_diagnostics_lock = threading.Lock()
        self._timeout_diagnostics_captured = False

    def _agent(self) -> AgentRpcClient:
        raw = self._session.agent()
        if self._diagnosing_agent is None or self._diagnosing_agent.raw is not raw:
            self._diagnosing_agent = _DiagnosingAgent(raw, self)
        return self._diagnosing_agent

    def _win_path(self, rel_path: str) -> str:
        return self._guest_game_dir + "\\" + rel_path.replace("/", "\\")

    def _write_win_text(self, agent: AgentRpcClient, path: str, text: str) -> None:
        agent.call("write_file", path=path, contentB64=base64.b64encode(text.encode("utf-8")).decode("ascii"))

    def read_game_file(self, rel_path: str) -> str | None:
        try:
            res = self._agent().call("read_file", path=self._win_path(rel_path))
            return base64.b64decode(res["contentB64"]).decode("utf-8", errors="replace")
        except Exception:
            return None

    def write_game_file(self, rel_path: str, content: bytes) -> None:
        self._agent().call("write_file", path=self._win_path(rel_path), contentB64=base64.b64encode(content).decode("ascii"))

    def remove_game_file(self, rel_path: str) -> None:
        """Delete a game file; a read-only hardlink is renamed into the case trash so the shared CAS object stays sealed."""
        agent = self._agent()
        proc_id = f"{self._proc_id}-rm-{secrets.token_hex(2)}"
        path = self._win_path(rel_path).replace("'", "''")
        trash = rf"{self._guest_case_dir}\trash".replace("'", "''")
        script = (
            "$ErrorActionPreference = 'Stop'; "
            f"$p = '{path}'; "
            f"$trash = '{trash}'; "
            "if (Test-Path -LiteralPath $p) { "
            "$item = Get-Item -LiteralPath $p -Force; "
            "if ($item.IsReadOnly) { "
            "New-Item -ItemType Directory -Force -Path $trash | Out-Null; "
            "$dest = Join-Path $trash ([guid]::NewGuid().ToString('N') + '-' + $item.Name); "
            "Move-Item -LiteralPath $p -Destination $dest } "
            "else { Remove-Item -LiteralPath $p -Force } }"
        )
        spawned = agent.call(
            "spawn",
            id=proc_id,
            argv=["powershell", "-NoProfile", "-NonInteractive", "-Command", script],
            cwd=self._guest_case_dir,
        )
        deadline = time.monotonic() + 60.0
        while time.monotonic() < deadline:
            st = agent.call("proc_status", id=proc_id)
            if not st.get("alive"):
                if int(st.get("returncode") or 0) != 0:
                    raise RuntimeError(
                        f"Windows VM client {self.name!r} failed to remove {rel_path!r} (code={st.get('returncode')})\n--- log ---\n{self._read_guest_log(spawned['logPath'])}"
                    )
                return
            time.sleep(0.05)
        agent.call("kill", id=proc_id)
        raise TimeoutError(
            f"Windows VM client {self.name!r} timed out removing {rel_path!r}\n--- log ---\n{self._read_guest_log(spawned['logPath'])}"
        )

    def _read_guest_log(self, path: str, agent: AgentRpcClient | None = None) -> str:
        try:
            res = (agent or self._agent()).call("read_file", path=path)
            return base64.b64decode(res["contentB64"]).decode("utf-8", errors="replace")
        except Exception:
            return ""

    def _diagnostic_agent(self, raw: AgentRpcClient) -> AgentRpcClient:
        return AgentRpcClient(raw.host, raw.port, timeout=5.0)

    def _capture_timeout_diagnostics(self, raw: AgentRpcClient) -> None:
        with self._timeout_diagnostics_lock:
            if self._timeout_diagnostics_captured:
                return
            self._timeout_diagnostics_captured = True
        try:
            try:
                agent = self._diagnostic_agent(raw)
                agent.call("ping")
            except Exception as e:
                print(f"Windows VM client {self.name!r} timeout diagnostics failed: guest agent unreachable ({e})", flush=True)
                return
            case_dir = self.client_root.parent.parent
            captures = (
                (f"client-{self.name}-timeout-thread-dump.log", lambda: self._timeout_thread_dump(agent)),
                (f"client-{self.name}-timeout-processes.log", lambda: self._timeout_process_snapshot(agent)),
            )
            for filename, capture in captures:
                try:
                    text = capture()
                except Exception as e:
                    print(f"Windows VM client {self.name!r} timeout capture {filename} failed: {e}", flush=True)
                    continue
                try:
                    (case_dir / filename).write_text(text, encoding="utf-8")
                except OSError as e:
                    print(f"Windows VM client {self.name!r} could not write {filename}: {e}", flush=True)
        except Exception as e:
            print(f"Windows VM client {self.name!r} timeout diagnostics failed: {e}", flush=True)

    def _timeout_thread_dump(self, agent: AgentRpcClient) -> str:
        proc_id = f"{self._proc_id}-threads-{secrets.token_hex(2)}"
        jcmd = rf"{self._guest_java_home}\bin\jcmd.exe"
        if agent.call("file_exists", path=jcmd).get("exists"):
            argv = [jcmd, "0", "Thread.print"]
        else:
            jstack = rf"{self._guest_java_home}\bin\jstack.exe"
            script = (
                f"$p = Get-Process java -ErrorAction SilentlyContinue | Sort-Object CPU -Descending | Select-Object -First 1; "
                f"if ($p) {{ & '{jstack}' $p.Id }} else {{ 'no java process' }}"
            )
            argv = ["powershell", "-NoProfile", "-NonInteractive", "-Command", script]
        return self._run_guest_capture(agent, proc_id, argv)

    def _timeout_process_snapshot(self, agent: AgentRpcClient) -> str:
        proc_id = f"{self._proc_id}-procs-{secrets.token_hex(2)}"
        script = (
            "$os = Get-CimInstance Win32_OperatingSystem; "
            "'free MiB: ' + [int]($os.FreePhysicalMemory / 1024) + ' of ' + [int]($os.TotalVisibleMemorySize / 1024); "
            "Get-Process | Sort-Object CPU -Descending | Select-Object -First 15 Name, Id, CPU, WorkingSet64 | Format-Table -AutoSize | Out-String -Width 200"
        )
        return self._run_guest_capture(agent, proc_id, ["powershell", "-NoProfile", "-NonInteractive", "-Command", script])

    def _run_guest_capture(self, agent: AgentRpcClient, proc_id: str, argv: list[str], timeout: float = 30.0) -> str:
        log_path = agent.call("spawn", id=proc_id, argv=argv, cwd=self._guest_case_dir)["logPath"]
        deadline = time.monotonic() + timeout
        while time.monotonic() < deadline and agent.call("proc_status", id=proc_id).get("alive"):
            time.sleep(0.2)
        return self._read_guest_log(log_path, agent=agent)

    def game_file_exists(self, rel_path: str) -> bool:
        return bool(self._agent().call("file_exists", path=self._win_path(rel_path)).get("exists"))

    def hold_file_lock(self, rel_path: str) -> str:
        return str(self._agent().call("hold_file_lock", path=self._win_path(rel_path))["lockId"])

    def hold_file_for_reading(self, rel_path: str, *, timeout: float = 60.0) -> str:
        """Holds the file from a separate reader process that shares only reads, like a scanner or archive viewer; release with kill_reader."""
        hold_id = f"{self._proc_id}-reader-{secrets.token_hex(2)}"
        path = self._win_path(rel_path).replace("'", "''")
        script = f"$held = [System.IO.File]::Open('{path}', 'Open', 'Read', 'Read'); Write-Output held; Start-Sleep -Seconds 3600"
        agent = self._agent()
        log_path = agent.call("spawn", id=hold_id, argv=["powershell", "-NoProfile", "-NonInteractive", "-Command", script], cwd=self._guest_case_dir)["logPath"]
        deadline = time.monotonic() + timeout
        while time.monotonic() < deadline:
            res = agent.call("read_file", path=log_path)
            if res.get("ok") and b"held" in base64.b64decode(res["contentB64"]):
                return hold_id
            if not agent.call("proc_status", id=hold_id).get("alive"):
                raise RuntimeError(f"the reader process exited before holding {rel_path}")
            time.sleep(0.5)
        agent.call("kill", id=hold_id)
        raise TimeoutError(f"the reader process did not hold {rel_path} within {timeout:.0f}s")

    def kill_reader(self, hold_id: str) -> None:
        self._agent().call("kill", id=hold_id)

    def arm_kill(self, rel_path: str, wanted: str, too_late: str, timeout: float = 120.0) -> Callable[[], None]:
        """The watch runs inside the guest: a round trip per look would miss a state that lasts milliseconds."""
        agent = self._agent()
        watch_id = f"{self._proc_id}-kill-{secrets.token_hex(2)}"
        path = self._win_path(rel_path).replace("'", "''")
        script = (
            "Write-Output armed; "
            f"$end = (Get-Date).AddSeconds({timeout:.0f}); "
            "while ((Get-Date) -lt $end) { "
            # Sharing deletes too, so the watch never keeps the client from replacing the file.
            f"try {{ $in = [System.IO.File]::Open('{path}', 'Open', 'Read', 'ReadWrite, Delete') }} catch {{ Start-Sleep -Milliseconds 1; continue }}; "
            "$text = (New-Object System.IO.StreamReader $in).ReadToEnd(); $in.Dispose(); "
            f"if ($text.Contains('{too_late}')) {{ Write-Output late; exit }}; "
            f"if ($text.Contains('{wanted}')) {{ Get-Process java, javaw -ErrorAction SilentlyContinue | Stop-Process -Force; Write-Output killed; exit }} }}; "
            "Write-Output never"
        )
        log_path = agent.call("spawn", id=watch_id, argv=["powershell", "-NoProfile", "-NonInteractive", "-Command", script], cwd=self._guest_case_dir)["logPath"]
        armed_by = time.monotonic() + 60.0
        while "armed" not in self._read_guest_log(log_path):
            if time.monotonic() > armed_by:
                raise TimeoutError(f"the watch on {rel_path} did not start")
            time.sleep(0.2)
        deadline = time.monotonic() + timeout + 30.0

        def kill() -> None:
            while time.monotonic() < deadline and agent.call("proc_status", id=watch_id).get("alive"):
                time.sleep(0.2)
            seen = self._read_guest_log(log_path)
            if "late" in seen:
                raise AssertionError(f"{rel_path} reached {too_late} before the client could be killed")
            if "killed" not in seen:
                raise TimeoutError(f"{rel_path} never reached {wanted}: {seen}")
            self.stop(force=True)

        return kill

    def release_file_lock(self, lock_id: str) -> None:
        self._agent().call("release_file_lock", lockId=lock_id)

    def create_junction(self, rel_link: str, rel_target: str) -> None:
        self._agent().call("create_junction", linkPath=self._win_path(rel_link), targetPath=self._win_path(rel_target))

    def link_game_dir(self) -> None:
        real = rf"{self._guest_case_dir}\linked-game"
        self._write_win_text(self._agent(), rf"{real}\options.txt", seed_options_text())
        self._agent().call("create_junction", linkPath=self._guest_game_dir, targetPath=real)

    def _guest_env(self) -> dict[str, str]:
        return {
            "APPDATA": self._guest_appdata,
            "HMC_HOME": self._guest_hmc_cache,
            "JAVA_HOME": self._guest_java_home,
            "AUTOMODPACK_DATA_ROOT": "automodpack",
        }

    def _write_guest_hmc_config(self, agent: AgentRpcClient) -> None:
        player_name, player_uuid = offline_identity(self.name)
        props = hmc_config_text(self._guest_hmc_cache, self._guest_game_dir, self._guest_java_home)
        self._write_win_text(agent, rf"{self._guest_appdata}\headlessmc\config.properties", props)
        for rel, text in offline_account_files(player_name, player_uuid).items():
            self._write_win_text(agent, rf"{self._guest_appdata}\headlessmc\{rel.replace('/', chr(92))}", text)

    def _ensure_guest_profile(self, agent: AgentRpcClient) -> None:
        with _GUEST_PREP_LOCK:
            if self._session.target_prepared(self.target.id):
                return
            receipt = rf"{self._guest_hmc_cache}\prepared-{self.target.id}.ok"
            if agent.call("file_exists", path=receipt).get("exists"):
                self._session.mark_target_prepared(self.target.id)
                return
            prep_id = f"prep-{self.target.id}"
            argv = [r"C:\amp\hmc.exe", "version", "install", *profile_args(self.target)]
            agent.call("spawn", id=prep_id, argv=argv, cwd=self._guest_hmc_cache, env=self._guest_env())
            deadline = time.monotonic() + 300.0
            while time.monotonic() < deadline:
                st = agent.call("proc_status", id=prep_id)
                if not st.get("alive"):
                    if int(st.get("returncode") or 0) != 0:
                        raise RuntimeError(f"Windows HMC install failed for {self.target.id} (code={st.get('returncode')})")
                    self._write_win_text(agent, receipt, "ok\n")
                    self._session.mark_target_prepared(self.target.id)
                    return
                time.sleep(0.5)
            raise TimeoutError(f"Windows HMC install for {self.target.id} timed out")

    def start(
        self,
        *,
        fast_timers: bool = True,
        render: bool = False,
        extra_jvm_args: list[str] | None = None,
        resolution: tuple[int, int] | None = None,
    ) -> None:
        width, height = resolution or ((1280, 720) if render else (854, 480))
        agent = self._agent()
        self._write_guest_hmc_config(agent)
        self._ensure_guest_profile(agent)
        if not self.game_file_exists("options.txt"):
            self._write_win_text(agent, rf"{self._guest_game_dir}\options.txt", seed_options_text())
        fml_toml = seed_fml_toml_text(self.target)
        if fml_toml is not None:
            self._write_win_text(agent, rf"{self._guest_game_dir}\config\fml.toml", fml_toml)
        jar_b64 = base64.b64encode(self.artifact.read_bytes()).decode("ascii")
        agent.call("write_file", path=rf"{self._guest_game_dir}\mods\{self.artifact.name}", contentB64=jar_b64)
        memory = str((self.settings.get("jvm") or {}).get("clientMemory", "1G"))
        jvm_args = client_jvm_args(
            self.settings, memory, self._guest_game_dir, self.token, fast_timers=fast_timers, render=render,
            extra_jvm_args=extra_jvm_args)
        argv = hmc_launch_argv(r"C:\amp\hmc.exe", self.target, jvm_args, render=render, width=width, height=height)
        # A fresh id per launch keeps every launch's output: a relaunch would otherwise overwrite the one before it.
        self._proc_id = f"{self._proc_base}-launch{len(self._launch_ids) + 1}"
        self._launch_ids.append(self._proc_id)
        agent.call("spawn", id=self._proc_id, argv=argv, cwd=self._guest_game_dir, env=self._guest_env())

    def wait_ready(self, timeout: float = 180.0) -> BridgeClient:
        agent = self._agent()
        deadline = time.monotonic() + timeout
        last_err: Exception | None = None
        while time.monotonic() < deadline:
            st = agent.call("proc_status", id=self._proc_id)
            if not st.get("alive"):
                raise RuntimeError(f"Windows VM client {self.name!r} exited early (code={st.get('returncode')})\n--- log ---\n{self.logs(60)}")
            raw = self.read_game_file(BRIDGE_STATE_REL)
            if raw:
                try:
                    data = json.loads(raw)
                    if data.get("status") == "ready" and data.get("port"):
                        bridge = VmBridgeClient(agent, int(data["port"]), self.token)
                        bridge.call("ping", timeout=5.0)
                        self.bridge = bridge
                        return bridge
                except Exception as e:
                    last_err = e
            time.sleep(0.2)
        raise TimeoutError(f"Windows VM client {self.name!r} bridge did not become ready within {timeout:.0f}s (last={last_err})\n--- guest ---\n{self.guest_snapshot()}\n--- log ---\n{self.logs(60)}")

    def guest_snapshot(self) -> str:
        """Free memory, the largest guest processes, and what each launcher is doing (CPU, children, sockets), so a client that never starts leaves evidence."""
        agent = self._agent()
        proc_id = f"{self._proc_id}-snapshot-{secrets.token_hex(2)}"
        script = (
            "$os = Get-CimInstance Win32_OperatingSystem; "
            "'free MiB: ' + [int]($os.FreePhysicalMemory / 1024) + ' of ' + [int]($os.TotalVisibleMemorySize / 1024); "
            "Get-Process | Sort-Object WorkingSet64 -Descending | Select-Object -First 15 Name, Id, "
            "@{n='MiB';e={[int]($_.WorkingSet64 / 1MB)}}, StartTime | Format-Table -AutoSize | Out-String -Width 200; "
            "Get-Process hmc -ErrorAction SilentlyContinue | ForEach-Object { "
            "'hmc ' + $_.Id + ' cpu ' + [int]$_.TotalProcessorTime.TotalSeconds + 's'; "
            "Get-CimInstance Win32_Process -Filter \"ParentProcessId=$($_.Id)\" | Select-Object Name, ProcessId, CommandLine | Format-List | Out-String -Width 400; "
            "Get-NetTCPConnection -OwningProcess $_.Id -ErrorAction SilentlyContinue | Select-Object RemoteAddress, RemotePort, State | Format-Table -AutoSize | Out-String }"
        )
        try:
            log_path = agent.call("spawn", id=proc_id, argv=["powershell", "-NoProfile", "-NonInteractive", "-Command", script], cwd=self._guest_case_dir)["logPath"]
            deadline = time.monotonic() + 30.0
            while time.monotonic() < deadline and agent.call("proc_status", id=proc_id).get("alive"):
                time.sleep(0.2)
            return self._read_guest_log(log_path)
        except Exception as e:
            return f"(guest snapshot failed: {e})"

    def wait_exit(self, timeout: float = 60.0) -> int:
        deadline = time.monotonic() + timeout
        while time.monotonic() < deadline:
            st = self._agent().call("proc_status", id=self._proc_id)
            if not st.get("alive"):
                return int(st.get("returncode") or 0)
            time.sleep(0.2)
        return 0

    def stop(self, *, force: bool = True) -> None:
        if not self._session.is_connected():
            return
        if self.bridge is not None and not force:
            try:
                self.bridge.quit()
            except Exception:
                pass
        try:
            if not force:
                self.wait_exit(timeout=15.0)
            self._agent().call("kill", id=self._proc_id)
        except Exception:
            pass

    def alive(self) -> bool:
        try:
            return bool(self._agent().call("proc_status", id=self._proc_id).get("alive"))
        except Exception:
            return False

    def logs(self, tail: int = 120) -> str:
        """The last `tail` lines across every launch of this client, each launch under its own header."""
        lines: list[str] = []
        for number, proc_id in enumerate(self._launch_ids, start=1):
            try:
                res = self._agent().call("read_file", path=rf"{self._guest_game_dir}\{proc_id}.stdout.log")
            except Exception:
                continue
            lines.append(f"--- launch {number} ---")
            lines.extend(base64.b64decode(res["contentB64"]).decode("utf-8", errors="replace").splitlines())
        return "\n".join(lines[-tail:])

    def game_log(self) -> str:
        return self.read_game_file("logs/latest.log") or ""
