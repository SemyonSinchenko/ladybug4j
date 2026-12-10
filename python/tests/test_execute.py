"""Database, Connection, execute, and the ownership of the imported stream struct."""

from __future__ import annotations

import datetime
import decimal
import gc
import math

import _child
import pyarrow as pa
import pytest

import ladybug4j
from conftest import BENCHMARK_DB, SMOKE_QUERY, SMOKE_ROWS
from ladybug4j import _bridge, _jvm, _stream, _values, connection as connection_module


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


def test_parameters(connection):
    table = connection.execute("MATCH (p:Person) WHERE p.ID = $id RETURN p.ID", {"id": 1000042}).get_as_arrow()
    assert rows(table) == [(1000042,)]
    assert _bridge.open_parameter_sets(connection._session) == 0


def test_supported_values_round_trip(connection):
    values = {"b": True, "i": -7, "s": "Grüße", "d": datetime.date(2011, 1, 1), "n": None, "x": -0.0}
    table = connection.execute("RETURN $b, $i, $s, $d, $n, $x", values).get_as_arrow()
    assert table.column_names == ["$b", "$i", "$s", "$d", "$n", "$x"]
    types = [field.type for field in table.schema]
    assert types[:4] == [pa.bool_(), pa.int64(), pa.large_utf8(), pa.date32()]
    assert types[5] == pa.float64()
    assert rows(table)[0][:5] == (True, -7, "Grüße", datetime.date(2011, 1, 1), None)
    assert math.copysign(1.0, rows(table)[0][5]) == -1.0


def test_special_floats_round_trip(connection):
    table = connection.execute("RETURN $a, $b", {"a": float("nan"), "b": float("inf")}).get_as_arrow()
    assert [field.type for field in table.schema] == [pa.float64(), pa.float64()]
    nan, inf = rows(table)[0]
    assert math.isnan(nan) and inf == math.inf


def test_boolean_is_not_an_integer(connection):
    with pytest.raises(ladybug4j.QueryError) as raised:
        connection.execute("MATCH (p:Person) WHERE p.ID = $id RETURN p.ID", {"id": True})
    assert "Cannot compare types INT64 and BOOL" in raised.value.message


@pytest.mark.parametrize("value", [2**100, 2**63, -(2**63) - 1, -(2**127), 2**127 - 1])
def test_integers_beyond_int64_round_trip_as_int128(connection, value):
    table = connection.execute("RETURN $w", {"w": value}).get_as_arrow()
    assert table.schema.field(0).type == pa.decimal128(38, 0)
    assert rows(table) == [(decimal.Decimal(value),)]
    assert _bridge.open_parameter_sets(connection._session) == 0


def test_exact_numerics_round_trip(connection):
    table = connection.execute("RETURN $w, $d", {"w": 2**100, "d": decimal.Decimal("-123.45")}).get_as_arrow()
    assert [field.type for field in table.schema] == [pa.decimal128(38, 0), pa.decimal128(5, 2)]
    assert rows(table) == [(decimal.Decimal(2**100), decimal.Decimal("-123.45"))]


@pytest.mark.parametrize(
    ("value", "arrow_type"),
    [
        (decimal.Decimal("12.340"), pa.decimal128(5, 3)),
        (decimal.Decimal("1E+3"), pa.decimal128(4, 0)),
        (decimal.Decimal("0.05"), pa.decimal128(2, 2)),
        (decimal.Decimal("-0"), pa.decimal128(1, 0)),
        (decimal.Decimal("9" * 38), pa.decimal128(38, 0)),
    ],
)
def test_decimal_parameter_types(connection, value, arrow_type):
    table = connection.execute("RETURN $d", {"d": value}).get_as_arrow()
    assert table.schema.field(0).type == arrow_type
    assert rows(table) == [(value,)]


@pytest.mark.parametrize(
    "value", [decimal.Decimal("NaN"), decimal.Decimal("Infinity"), decimal.Decimal("1" * 39), decimal.Decimal("0." + "0" * 38 + "1")]
)
def test_decimal_out_of_range(connection, monkeypatch, value):
    prepared = []
    monkeypatch.setattr(connection_module._bridge, "prepare", lambda *args: prepared.append(args))
    with pytest.raises(ladybug4j.QueryError) as raised:
        connection.execute("RETURN $dec", {"dec": value})
    assert "dec" in raised.value.message
    assert prepared == []


def test_narrow_decimals_export_as_decimal128(connection):
    # Native exports a negative narrow decimal with its upper bytes zero; Ladybug4j sign-extends.
    table = connection.execute(
        "RETURN CAST(-1.5 AS DECIMAL(4, 1)) AS a, CAST(-123456.789 AS DECIMAL(18, 3)) AS b"
    ).get_as_arrow()
    assert [field.type for field in table.schema] == [pa.decimal128(4, 1), pa.decimal128(18, 3)]
    assert rows(table) == [(decimal.Decimal("-1.5"), decimal.Decimal("-123456.789"))]


@pytest.mark.parametrize("value", [2**127, -(2**127) - 1])
def test_integer_out_of_range(connection, monkeypatch, value):
    prepared = []
    monkeypatch.setattr(connection_module._bridge, "prepare", lambda *args: prepared.append(args))
    with pytest.raises(ladybug4j.QueryError) as raised:
        connection.execute("RETURN $big", {"big": value})
    assert "big" in raised.value.message
    assert prepared == []


def test_timestamps_round_trip(connection):
    naive = datetime.datetime(1969, 12, 31, 23, 59, 59, 999999)
    aware = datetime.datetime(2020, 1, 1, 2, 0, tzinfo=datetime.timezone(datetime.timedelta(hours=2)))
    table = connection.execute("RETURN $t, $z", {"t": naive, "z": aware}).get_as_arrow()
    assert [field.type for field in table.schema] == [pa.timestamp("us"), pa.timestamp("us", tz="UTC")]
    assert table.cast(pa.schema([("$t", pa.int64()), ("$z", pa.int64())])).to_pylist() == [
        {"$t": -1, "$z": 1577836800000000}
    ]
    assert _bridge.open_parameter_sets(connection._session) == 0


@pytest.mark.parametrize(
    ("value", "expected"),
    [
        (datetime.datetime(1, 1, 1), ("TIMESTAMP", -62135596800000000)),
        (datetime.datetime(9999, 12, 31, 23, 59, 59, 999999), ("TIMESTAMP", 253402300799999999)),
        (datetime.datetime(1970, 1, 1, 0, 0, 0, 1, tzinfo=datetime.timezone.utc), ("TIMESTAMP_TZ", 1)),
        (
            datetime.datetime(1, 1, 1, 23, 0, tzinfo=datetime.timezone(datetime.timedelta(hours=23, minutes=59))),
            ("TIMESTAMP_TZ", -62135596800000000 - 59 * 60_000_000),
        ),
    ],
)
def test_datetime_parameters_map_to_microseconds(value, expected):
    assert connection_module._parameter_values({"t": value}) == [("timestamp", "t", expected)]


def test_a_date_stays_a_date():
    assert connection_module._parameter_values({"d": datetime.date(1969, 12, 31)}) == [("date", "d", -1)]


@pytest.mark.parametrize(
    ("value", "fields"),
    [
        (datetime.timedelta(days=-1, microseconds=5), (0, -1, 5)),
        (datetime.timedelta(0), (0, 0, 0)),
        (datetime.timedelta(days=1, seconds=2, microseconds=3), (0, 1, 2_000_003)),
        (datetime.timedelta(microseconds=-1), (0, -1, 86_399_999_999)),
        (datetime.timedelta.min, (0, -999_999_999, 0)),
        (datetime.timedelta.max, (0, 999_999_999, 86_399_999_999)),
    ],
    ids=["delta-example", "zero", "positive", "minus-one-microsecond", "min", "max"],
)
def test_a_timedelta_round_trips_as_its_exact_interval(connection, value, fields):
    assert connection_module._parameter_values({"p": value}) == [("interval", "p", fields)]
    table = connection.execute("RETURN $p AS p", {"p": value}).get_as_arrow()
    assert table.schema.field("p").type == pa.month_day_nano_interval()
    months, days, micros = fields
    assert table.column("p").to_pylist() == [pa.MonthDayNano([months, days, micros * 1000])]
    assert ladybug4j.python_values(table.column("p")) == [_values.interval_text(months, days, micros)]


def test_a_timedelta_subclass_is_an_interval_and_a_failed_prepare_keeps_no_parameter_set(connection):
    class Span(datetime.timedelta):
        pass

    table = connection.execute("RETURN $p AS p", {"p": Span(days=2)}).get_as_arrow()
    assert table.column("p").to_pylist() == [pa.MonthDayNano([0, 2, 0])]
    session = connection._require_open()
    with pytest.raises(ladybug4j.Ladybug4jError):
        connection.execute("RETURN $p +", {"p": datetime.timedelta(days=1)})
    assert connection_module._bridge.open_parameter_sets(session) == 0


@pytest.mark.parametrize(
    "value", [datetime.time(1, 2), {"a": 1}, [datetime.time(1, 2)]]
)
def test_unsupported_value_type(connection, monkeypatch, value):
    prepared = []
    monkeypatch.setattr(connection_module._bridge, "prepare", lambda *args: prepared.append(args))
    with pytest.raises(ladybug4j.UnsupportedFeatureError) as raised:
        connection.execute("RETURN $v", {"v": value})
    assert raised.value.code == "LBJ-main-client-parameter-types"
    element = value[0] if isinstance(value, list) else value
    assert "v" in raised.value.message and type(element).__name__ in raised.value.message
    assert prepared == []


def test_non_string_key(connection, monkeypatch):
    prepared = []
    monkeypatch.setattr(connection_module._bridge, "prepare", lambda *args: prepared.append(args))
    with pytest.raises(TypeError):
        connection.execute("RETURN 1", {1: 1})
    assert prepared == []


def test_one_parameter_set_per_execute(connection, monkeypatch):
    session = connection._session
    # Success, a binder failure, and a failing setter each leave no parameter set behind.
    connection.execute("RETURN $x", {"x": 1}).close()
    assert _bridge.open_parameter_sets(session) == 0
    with pytest.raises(ladybug4j.QueryError):
        connection.execute("RETURN [1, $x]", {"x": "s"})
    assert _bridge.open_parameter_sets(session) == 0
    with pytest.raises(ladybug4j.Ladybug4jError):
        connection.execute("RETURN $x", {"x": "\ud800"})
    assert _bridge.open_parameter_sets(session) == 0
    real_set = _bridge._set_parameter

    def failing_set(session, handle, kind, name, value):
        if name == "y":
            raise RuntimeError("injected setter failure")
        real_set(session, handle, kind, name, value)

    monkeypatch.setattr(_bridge, "_set_parameter", failing_set)
    with pytest.raises(RuntimeError):
        connection.execute("RETURN $x, $y", {"x": 1, "y": 2})
    assert _bridge.open_parameter_sets(session) == 0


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
