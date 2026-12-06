"""`autotester windows-vm` subcommand: status, golden image init, and live snapshot control."""
from __future__ import annotations

import json
import os
import shutil
import socket
import subprocess
import sys
import time
from pathlib import Path

from .windows_agent_client import AgentRpcClient
from .windows_qemu import WindowsVmConfig, build_qemu_argv, disk_has_snapshot, start_swtpm


def cli_windows_vm(args, settings: dict) -> int:
    cfg = WindowsVmConfig.from_settings(settings)
    if args.vm_action == "status":
        kvm = os.access("/dev/kvm", os.R_OK | os.W_OK)
        qemu = shutil.which("qemu-system-x86_64") or "MISSING"
        snap = disk_has_snapshot(cfg.golden_disk, cfg.snapshot_name) if cfg.golden_disk.is_file() else False
        print(f"KVM:          {'OK (/dev/kvm)' if kvm else 'UNAVAILABLE'}")
        print(f"QEMU:         {qemu}")
        print(f"Golden image: {cfg.golden_disk} ({'PRESENT' if cfg.golden_disk.is_file() else 'NOT CREATED'})")
        print(f"Snapshot:     {cfg.snapshot_name} ({'SAVED' if snap else 'NOT SAVED'})")
        return 0 if kvm and qemu != "MISSING" else 1

    if args.vm_action == "init":
        cfg.vm_dir.mkdir(parents=True, exist_ok=True)
        if getattr(args, "from_disk", None):
            backing = args.from_disk.expanduser().resolve()
            if not backing.is_file():
                print(f"Backing disk not found: {backing}", file=sys.stderr)
                return 1
            if cfg.golden_disk.exists():
                cfg.golden_disk.unlink()
            subprocess.run(["qemu-img", "create", "-f", "qcow2", "-b", str(backing), "-F", "qcow2", str(cfg.golden_disk)], check=True)
            src_tpm = backing.parent / "tpm"
            if src_tpm.is_dir():
                dst_tpm = cfg.vm_dir / "tpm"
                shutil.rmtree(dst_tpm, ignore_errors=True)
                shutil.copytree(src_tpm, dst_tpm, ignore=shutil.ignore_patterns("*.sock"))
            print(f"Created CoW golden overlay {cfg.golden_disk} backed by {backing}")
            return 0
        if not cfg.golden_disk.is_file():
            subprocess.run(["qemu-img", "create", "-f", "qcow2", str(cfg.golden_disk), args.disk_size], check=True)
            print(f"Created {cfg.golden_disk} ({args.disk_size})")
        if args.iso:
            qmp = cfg.vm_dir / "init-qmp.sock"
            tpm_proc, tpm_sock = (start_swtpm(cfg.vm_dir / "tpm") if cfg.tpm else (None, None))
            try:
                argv = build_qemu_argv(
                    cfg,
                    host_agent_port=cfg.guest_agent_port,
                    qmp_socket=qmp,
                    tpm_socket=tpm_sock,
                    load_snapshot=False,
                    ephemeral=False,
                    iso=args.iso,
                    virtio_iso=args.virtio_iso,
                    display="gtk",
                )
                print("Launching Windows installer VM:", " ".join(argv))
                subprocess.run(argv, check=True)
            finally:
                if tpm_proc is not None:
                    tpm_proc.terminate()
        return 0

    if args.vm_action == "snapshot":
        if not cfg.golden_disk.is_file():
            print(f"Missing golden disk {cfg.golden_disk}; run `autotester windows-vm init` first.", file=sys.stderr)
            return 1
        qmp_path = cfg.vm_dir / "snap-qmp.sock"
        qmp_path.unlink(missing_ok=True)
        tpm_proc, tpm_sock = (start_swtpm(cfg.vm_dir / "tpm") if cfg.tpm else (None, None))
        argv = build_qemu_argv(
            cfg,
            host_agent_port=cfg.guest_agent_port,
            qmp_socket=qmp_path,
            tpm_socket=tpm_sock,
            ssh_host_port=2222,
            load_snapshot=False,
            ephemeral=False,
        )
        proc = subprocess.Popen(argv, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        try:
            agent = AgentRpcClient("127.0.0.1", cfg.guest_agent_port, timeout=3.0)
            deadline = time.monotonic() + 180.0
            while time.monotonic() < deadline:
                if proc.poll() is not None:
                    raise RuntimeError(f"QEMU exited early while waiting for Windows agent (code={proc.returncode})")
                try:
                    agent.call("ping")
                    break
                except Exception:
                    time.sleep(1.0)
            else:
                raise TimeoutError("Windows guest agent did not respond within 180s (ensure windows_agent.py autostart is configured)")
            with socket.socket(socket.AF_UNIX, socket.SOCK_STREAM) as qmp:
                qmp.settimeout(180.0)
                qmp.connect(str(qmp_path))
                qmp_r = qmp.makefile("r", encoding="utf-8")
                qmp_r.readline()  # greeting
                qmp.sendall(b'{"execute":"qmp_capabilities"}\n')
                qmp_r.readline()  # capabilities ack
                cmd = json.dumps({"execute": "human-monitor-command", "arguments": {"command-line": f"savevm {cfg.snapshot_name}"}}) + "\n"
                qmp.sendall(cmd.encode("utf-8"))
                while True:
                    line = qmp_r.readline()
                    if not line:
                        raise RuntimeError("QMP closed while saving snapshot")
                    msg = json.loads(line)
                    if "error" in msg:
                        raise RuntimeError(f"QMP savevm failed: {msg['error']}")
                    if "return" in msg:
                        break
                qmp.sendall(b'{"execute":"quit"}\n')
            proc.wait(timeout=60)
            print(f"Saved live RAM snapshot {cfg.snapshot_name!r} in {cfg.golden_disk}")
            return 0
        finally:
            if proc.poll() is None:
                proc.terminate()
            if tpm_proc is not None:
                tpm_proc.terminate()
    return 1
