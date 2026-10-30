"""Database, Connection, execute, and the ownership of the imported stream struct."""

from __future__ import annotations

import gc

import _child
import pyarrow as pa
import pytest

import ladybug4j
from conftest import BENCHMARK_DB, SMOKE_QUERY, SMOKE_ROWS
from ladybug4j import _bridge, _jvm, _stream, connection as connection_module


@pytest.fixture
def connection(jvm):
    with ladybug4j.Database(BENCHMARK_DB) as database, ladybug4j.Connection(database) as connection:
        yield connection


def rows(table: pa.Table) -> list[tuple]:
    return [tuple(row.values()) for row in table.to_pylist()]


def test_the_smoke_query_returns_its_hand_checked_rows(connection):
    table = connection.execute(SMOKE_QUERY).get_as_arrow()
    assert table.schema == pa.schema([("p.ID", pa.int64()), ("p.lastName", pa.large_utf8())])
    assert rows(table) == SMOKE_ROWS


@pytest.mark.parametrize("parameters", [None, {}])
def test_no_parameters_run_the_query(connection, parameters):
    assert rows(connection.execute(SMOKE_QUERY, parameters).get_as_arrow()) == SMOKE_ROWS


def test_parameters_are_unsupported_and_nothing_is_prepared(connection, monkeypatch):
    prepared = []
    monkeypatch.setattr(connection_module._bridge, "prepare", lambda *args: prepared.append(args))
    with pytest.raises(ladybug4j.UnsupportedFeatureError) as raised:
        connection.execute(SMOKE_QUERY, {"name": "First001"})
    assert raised.value.code == "LBJ-main-client-parameters"
    assert prepared == []


def test_a_failing_import_releases_the_filled_stream(connection, monkeypatch):
    gc.collect()
    baseline = _bridge.live_export_count()
    structs, released = [], []

    class RecordedStream(_stream.ArrowArrayStream):
        def __init__(self):
            super().__init__()
            structs.append(self)

    real_release = _stream._RELEASE

    def spy_release(pointer):
        function = real_release(pointer)
        return lambda address: (released.append(address), function(address))

    def failing_import(address):
        raise pa.ArrowInvalid("planted import failure")

    monkeypatch.setattr(_stream, "ArrowArrayStream", RecordedStream)
    monkeypatch.setattr(_stream, "_RELEASE", spy_release)
    monkeypatch.setattr(_stream, "import_stream", failing_import)
    with pytest.raises(ladybug4j.Ladybug4jError) as raised:
        connection.execute(SMOKE_QUERY)
    assert raised.value.code == "LBJ-python-arrow-import"
    assert "planted import failure" in raised.value.message
    assert f"(logs: {_jvm.log_directory()})" in raised.value.message
    assert len(structs) == 1 and len(released) == 1
    assert structs[0].release is None
    assert _bridge.live_export_count() == baseline


def test_a_failing_export_leaves_release_null(connection, monkeypatch):
    structs = []

    class RecordedStream(_stream.ArrowArrayStream):
        def __init__(self):
            super().__init__()
            structs.append(self)

    real_export = _bridge.export_stream

    def export_after_close(session, handle, address):
        _bridge.close_result(session, handle)
        real_export(session, handle, address)

    monkeypatch.setattr(_stream, "ArrowArrayStream", RecordedStream)
    monkeypatch.setattr(connection_module._bridge, "export_stream", export_after_close)
    with pytest.raises(ladybug4j.Ladybug4jError) as raised:
        connection.execute(SMOKE_QUERY)
    assert raised.value.code == "LBJ-client-stale-handle"
    assert len(structs) == 1
    assert (structs[0].get_schema, structs[0].get_next, structs[0].release) == (None, None, None)


WITHOUT_TEXTUAL = """
    import json, sys

    class BlockTextual:
        # Makes the tui extra look uninstalled: every import of textual fails.
        def find_spec(self, name, path=None, target=None):
            if name == "textual" or name.startswith("textual."):
                raise ModuleNotFoundError(f"No module named {name!r}")
            return None

    sys.meta_path.insert(0, BlockTextual())
    import ladybug4j
    ladybug4j.start(log_directory=sys.argv[1])
    with ladybug4j.Database(sys.argv[2]) as database:
        rows = ladybug4j.Connection(database).execute(sys.argv[3]).get_as_arrow().num_rows
    print(json.dumps({"rows": rows, "textual": any(name.split(".")[0] == "textual" for name in sys.modules)}))
    """


def test_the_library_runs_queries_without_the_tui_extra(tmp_path):
    report = _child.report(_child.run(WITHOUT_TEXTUAL, str(tmp_path), str(BENCHMARK_DB), SMOKE_QUERY))
    assert report == {"rows": len(SMOKE_ROWS), "textual": False}
