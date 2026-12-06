"""Host-side JSON-RPC transport to the Windows guest agent, including bridge tunneling."""
from __future__ import annotations

import json
import socket
import threading
from typing import Any

from .bridge import BridgeClient, BridgeError


class AgentRpcClient:
    """TCP JSON-RPC client speaking to windows_agent.py inside the KVM Windows VM."""

    def __init__(self, host: str, port: int, timeout: float = 30.0):
        self.host = host
        self.port = port
        self.timeout = timeout
        self._lock = threading.Lock()
        self._next_id = 1

    def call(self, op: str, **params: Any) -> dict[str, Any]:
        with self._lock:
            req_id = self._next_id
            self._next_id += 1
        payload = {"id": req_id, "op": op, **params}
        raw = (json.dumps(payload, separators=(",", ":")) + "\n").encode("utf-8")
        with socket.create_connection((self.host, self.port), timeout=self.timeout) as sock:
            sock.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
            sock.sendall(raw)
            line = sock.makefile("r", encoding="utf-8").readline()
        if not line:
            raise ConnectionError(f"Windows guest agent closed connection on {op!r}")
        resp = json.loads(line)
        if not resp.get("ok"):
            raise RuntimeError(f"Windows guest agent {op!r} failed: {resp.get('error')}")
        return resp


class VmBridgeClient(BridgeClient):
    """BridgeClient that tunnels JSON-RPC calls through the Windows guest agent."""

    def __init__(self, agent: AgentRpcClient, guest_bridge_port: int, token: str, timeout: float = 20.0):
        super().__init__(host="127.0.0.1", port=guest_bridge_port, token=token, timeout=timeout)
        self._agent = agent

    def call(self, op: str, timeout: float | None = None, **params: Any) -> dict[str, Any]:
        req_id = self._next_id
        self._next_id += 1
        payload = {"reqId": req_id, "token": self.token, "op": op, **params}
        res = self._agent.call("bridge_call", port=self.port, payload=payload, timeout=timeout or self.timeout)
        inner = res["response"]
        if not inner.get("ok"):
            raise BridgeError(str(inner.get("error", "bridge call failed")), code=str(inner.get("code", "")))
        return inner
