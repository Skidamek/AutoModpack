import uuid

from automodpack_autotester.velocity import AUTOMODPACK_MARKER, marker_uuid


def test_marker_uuid_matches_mcholepunch():
    # HolepunchMarker.create(Marker.derive("automodpack:holepunch-marker"), 0, 12345) in mcholepunch 0.2.0
    assert str(uuid.UUID(bytes=marker_uuid(AUTOMODPACK_MARKER, 12345))) == "5d5db125-dcb5-4e67-b920-b92f4c003039"
