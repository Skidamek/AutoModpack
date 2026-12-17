"""`autotester windows-vm` subcommand: status and golden image init."""
from __future__ import annotations

import os
import shutil
import subprocess
import sys

from .windows_qemu import WindowsVmConfig, build_qemu_argv, start_swtpm
from .windows_warm import WarmSnapshot


def cli_windows_vm(args, settings: dict) -> int:
    cfg = WindowsVmConfig.from_settings(settings)
    if args.vm_action == "status":
        kvm = os.access("/dev/kvm", os.R_OK | os.W_OK)
        qemu = shutil.which("qemu-system-x86_64") or "MISSING"
        warm = WarmSnapshot(cfg).current()
        print(f"KVM:          {'OK (/dev/kvm)' if kvm else 'UNAVAILABLE'}")
        print(f"QEMU:         {qemu}")
        print(f"Golden image: {cfg.golden_disk} ({'PRESENT' if cfg.golden_disk.is_file() else 'NOT CREATED'})")
        print(f"Warm state:   {'SAVED' if warm else 'NOT SAVED (built on the next run)'}")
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

    return 1
