"""Static provider-contract checks: both client runtimes must expose the exact ClientProcess surface."""
from __future__ import annotations

import inspect
from typing import Any, get_type_hints

from automodpack_autotester.local import LocalClient
from automodpack_autotester.provider import ClientProcess
from automodpack_autotester.windows_client import WindowsVmClient


def _protocol_methods() -> dict[str, Any]:
    return {name: member for name, member in vars(ClientProcess).items() if inspect.isfunction(member) and not name.startswith("_")}


def _shape(method: Any) -> tuple[tuple[Any, ...], Any]:
    parameters = inspect.signature(method).parameters.values()
    hints = get_type_hints(method)
    return tuple((parameter.name, parameter.kind, parameter.default, hints.get(parameter.name)) for parameter in parameters), hints.get("return")


def _assert_matches_protocol(client: type) -> None:
    protocol_methods = _protocol_methods()
    assert protocol_methods, "ClientProcess must declare at least one method"
    for name, protocol_method in protocol_methods.items():
        implementation = getattr(client, name, None)
        assert implementation is not None, f"{client.__name__} is missing ClientProcess.{name}"
        assert _shape(implementation) == _shape(protocol_method), (
            f"{client.__name__}.{name}{inspect.signature(implementation)} does not match "
            f"ClientProcess.{name}{inspect.signature(protocol_method)}"
        )


def test_local_client_matches_client_process():
    _assert_matches_protocol(LocalClient)


def test_windows_vm_client_matches_client_process():
    _assert_matches_protocol(WindowsVmClient)
