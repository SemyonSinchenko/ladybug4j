"""The console command's output writers over in-memory tables."""

from __future__ import annotations

import asyncio
import datetime
import io
import json
import random

import pyarrow as pa
import pyarrow.ipc as pa_ipc
import pytest
from textual.app import App, ComposeResult

import ladybug4j
from conftest import REPOSITORY
from ladybug4j import _output, _values
from ladybug4j.tui.grid import ResultGrid

ROWS = pa.table(
    {
        "id": pa.array([1, 2**62 + 1, None], pa.int64()),
        "name": pa.array(['a,"b', None, "ü"], pa.large_string()),
    }
)
EMPTY = ROWS.slice(0, 0)


def written(writer, table: pa.Table) -> bytes:
    out = io.BytesIO()
    writer(table, out)
    return out.getvalue()


def test_table_aligns_columns_and_leaves_nulls_empty():
    assert written(_output.write_table, ROWS).decode("utf-8").splitlines() == [
        "id                  | name",
        "--------------------+-----",
        '1                   | a,"b',
        "4611686018427387905 |",
        "                    | ü",
    ]


def test_csv_quotes_strings_and_writes_nulls_as_empty_fields():
    assert written(_output.write_csv, ROWS).decode("utf-8").splitlines() == [
        '"id","name"',
        '1,"a,""b"',
        "4611686018427387905,",
        ',"ü"',
    ]


def test_json_lines_keep_integers_exact_and_nulls_null():
    lines = written(_output.write_json, ROWS).decode("utf-8").splitlines()
    assert [json.loads(line) for line in lines] == [
        {"id": 1, "name": 'a,"b'},
        {"id": 4611686018427387905, "name": None},
        {"id": None, "name": "ü"},
    ]
    assert lines[2] == '{"id": null, "name": "ü"}'


def test_json_writes_non_finite_floats_as_strings():
    table = pa.table({"x": pa.array([1.5, float("nan"), float("inf"), float("-inf"), None])})
    assert [json.loads(line)["x"] for line in written(_output.write_json, table).splitlines()] == [
        1.5,
        "NaN",
        "Infinity",
        "-Infinity",
        None,
    ]


def int128_column(values: list[int | None]) -> pa.Array:
    """A decimal128(38, 0) column as the engine exports INT128: raw 16-byte two's complement.

    pyarrow cannot build values beyond 38 digits from Python, but INT128 reaches 2**127 - 1."""
    data = b"".join((value or 0).to_bytes(16, "little", signed=True) for value in values)
    validity = sum(1 << row for row, value in enumerate(values) if value is not None)
    return pa.Array.from_buffers(
        pa.decimal128(38, 0),
        len(values),
        [pa.py_buffer(validity.to_bytes((len(values) + 7) // 8, "little")), pa.py_buffer(data)],
    )


INT128 = pa.table({"big": int128_column([2**127 - 1, -(2**127), None, 2**63])})


def test_int128_prints_its_digits_without_a_decimal_point():
    assert written(_output.write_table, INT128).decode("utf-8").splitlines() == [
        "big",
        "-" * 40,
        "170141183460469231731687303715884105727",
        "-170141183460469231731687303715884105728",
        "",
        "9223372036854775808",
    ]
    assert written(_output.write_csv, INT128).decode("utf-8").splitlines() == [
        '"big"',
        "170141183460469231731687303715884105727",
        "-170141183460469231731687303715884105728",
        "",
        "9223372036854775808",
    ]


def test_json_writes_int128_as_exact_numbers():
    lines = written(_output.write_json, INT128).decode("utf-8").splitlines()
    assert lines[0] == '{"big": 170141183460469231731687303715884105727}'
    assert [json.loads(line)["big"] for line in lines] == [2**127 - 1, -(2**127), None, 2**63]


def test_types_without_a_json_form_are_cast_to_string():
    table = pa.table(
        {
            "day": pa.array([datetime.date(2020, 1, 2), None], pa.date32()),
            "flag": pa.array([True, None]),
            "id": pa.array([{"offset": 3, "table": 1}, None], pa.struct([("offset", pa.int64()), ("table", pa.int64())])),
        }
    )
    lines = [json.loads(line) for line in written(_output.write_json, table).splitlines()]
    assert lines == [
        {"day": "2020-01-02", "flag": True, "id": '{"offset": 3, "table": 1}'},
        {"day": None, "flag": None, "id": None},
    ]
    assert written(_output.write_table, table).decode("utf-8").splitlines()[2].startswith("2020-01-02 | true ")
    assert '2020-01-02,true,"{""offset"": 3, ""table"": 1}"' in written(_output.write_csv, table).decode("utf-8")


@pytest.mark.parametrize(
    ("writer", "expected"),
    [
        (_output.write_table, b"id | name\n---+-----\n"),
        (_output.write_csv, b'"id","name"\n'),
        (_output.write_json, b""),
    ],
)
def test_an_empty_result_prints_only_the_header(writer, expected):
    assert written(writer, EMPTY) == expected


def test_arrow_round_trips():
    table = pa.Table.from_batches([*ROWS.to_batches(max_chunksize=2)])
    reader = pa_ipc.open_stream(written(_output.write_arrow, table))
    batches = list(reader)
    assert len(batches) == 2
    assert pa.Table.from_batches(batches).equals(table)


def test_an_empty_arrow_stream_has_the_schema_and_no_batches():
    reader = pa_ipc.open_stream(written(_output.write_arrow, EMPTY))
    assert reader.schema == EMPTY.schema
    assert list(reader) == []


INTERVAL_ROOT = REPOSITORY / "fixtures/native-v49/node-scan/interval-db"
INTERVAL_DB = INTERVAL_ROOT / "interval-db"
INTERVAL_CAPTURES = json.loads((INTERVAL_ROOT / "api-captures.json").read_text(encoding="utf-8"))["results"]
INTERVAL_EXPECTED = json.loads((INTERVAL_ROOT / "expected-values.json").read_text(encoding="utf-8"))["tables"]
EXPRESSION_CASES = REPOSITORY / "fixtures/native-v49/expression/expression-cases.tsv"
INT64_MIN = -(2**63)
INT64_MAX = 2**63 - 1
INT32_MIN = -(2**31)
INT32_MAX = 2**31 - 1
# The largest microsecond count whose nanoseconds fit the export's signed 64-bit field.
EXPORT_MICROS = INT64_MAX // 1000


def exportable(value: object) -> bool:
    """Whether every ``[months, days, micros]`` inside a fixture value fits the Arrow export."""
    if isinstance(value, dict):
        return all(exportable(field) for field in value.values())
    if isinstance(value, list):
        if len(value) == 3 and all(isinstance(field, int) for field in value):
            return -EXPORT_MICROS <= value[2] <= EXPORT_MICROS
        return all(exportable(element) for element in value)
    return True


EXPORTABLE_IDS = [
    row["id"] for row in INTERVAL_EXPECTED["N"]["rows"] if exportable({k: v for k, v in row.items() if k != "id"})
]


@pytest.fixture(scope="module")
def interval_database(jvm):
    with ladybug4j.Database(INTERVAL_DB) as database:
        yield database


def captured_text(cell: object) -> str | None:
    """Native's text of a captured cell: a scalar INTERVAL is ``[months, days, micros, text]``."""
    text = cell[3] if isinstance(cell, list) else cell
    return text if text not in (None, "") else None


def test_interval_text_equals_every_committed_expression_fixture_value():
    compared = 0
    for line in EXPRESSION_CASES.read_text(encoding="utf-8").splitlines():
        record = line.split("\t")
        if record[0] in ("interval-value", "interval-text-beyond-native"):
            months, days, micros = (int(field) for field in record[1].split(","))
            assert _values.interval_text(months, days, micros) == record[2], line
            compared += 1
    assert compared == 38


def test_interval_text_equals_the_java_formatter(jvm):
    import jpype

    formatter = jpype.JClass("io.github.semyonsinchenko.ladybug4j.function.scalar.IntervalText")
    rng = random.Random(14481)
    extremes = [0, 1, -1, 11, 12, 13, -12, -13, INT32_MIN, INT32_MAX]
    micros = [0, 1, -1, 999_999, 1_000_000, 3_600_000_000, 86_400_000_000, INT64_MAX, INT64_MIN, INT64_MIN + 1]
    triples = [(m, d, t) for m in extremes for d in extremes for t in micros]
    triples += [
        (rng.randint(INT32_MIN, INT32_MAX), rng.randint(INT32_MIN, INT32_MAX), rng.randint(INT64_MIN, INT64_MAX))
        for _ in range(2000)
    ]
    for months, days, time in triples:
        java = str(formatter.format(jpype.JInt(months), jpype.JInt(days), jpype.JLong(time)))
        assert _values.interval_text(months, days, time) == java, (months, days, time)


@pytest.mark.parametrize(
    ("capture", "query", "columns"),
    [
        ("top-level-N", "MATCH (n:N) WHERE n.id IN {ids} RETURN n.id, n.i ORDER BY n.id", [1]),
        (
            "nested-text-N",
            "MATCH (n:N) WHERE n.id IN {ids} RETURN n.id, n.li, n.ai, n.si, n.mi, n.ui ORDER BY n.id",
            [1, 2, 3, 4, 5],
        ),
    ],
)
def test_interval_cells_equal_the_native_captures(interval_database, capture, query, columns):
    table = ladybug4j.Connection(interval_database).execute(query.format(ids=EXPORTABLE_IDS)).get_as_arrow()
    wanted = set(EXPORTABLE_IDS)
    rows = [row for row in INTERVAL_CAPTURES[capture]["rows"] if int(row[0]) in wanted]
    assert table.num_rows == len(rows) == len(EXPORTABLE_IDS)
    for column in columns:
        texts = ladybug4j.interval_value_texts(table.column(column), table.schema.field(column))
        assert texts == [captured_text(row[column]) for row in rows], table.column_names[column]


def test_python_values_give_interval_text_at_every_nesting(interval_database):
    query = "MATCH (n:N) WHERE n.id = 0 RETURN n.i, n.li, n.si, n.mi, n.ui"
    table = ladybug4j.Connection(interval_database).execute(query).get_as_arrow()
    assert [ladybug4j.python_values(column)[0] for column in table.columns] == [
        "1 month",
        ["1 month", None],
        {"a": None, "b": 0},
        [("k", "1 month"), ("l", "30 days")],
        "1 month",
    ]
    assert table.schema.field(0).type == pa.month_day_nano_interval()


@pytest.mark.parametrize(
    ("query", "needles"),
    [
        ("MATCH (n:N) WHERE n.id = 0 RETURN n", ["i: 1 month", "li: [1 month,]", "mi: {k=1 month, l=30 days}"]),
        ("MATCH (a:N)-[e:R]->(b:N) WHERE a.id = 0 RETURN e", ["i: 1 month"]),
        ("MATCH p = (a:N)-[:R]->(b:N) WHERE a.id = 0 RETURN p", ["i: 1 month", "_RELS: ["]),
    ],
    ids=["node", "relationship", "path"],
)
def test_csv_prints_interval_text_inside_graph_values(interval_database, query, needles):
    table = ladybug4j.Connection(interval_database).execute(query).get_as_arrow()
    text = written(_output.write_csv, table).decode("utf-8")
    for needle in needles:
        assert needle in text


def test_writers_print_a_top_level_interval_as_native_text(interval_database):
    query = "RETURN interval('1 year 2 mons 3 days 04:05:06.5') AS i, CAST(NULL AS INTERVAL) AS n"
    table = ladybug4j.Connection(interval_database).execute(query).get_as_arrow()
    native = "1 year 2 months 3 days 04:05:06.5"
    assert written(_output.write_csv, table).decode("utf-8").splitlines() == ['"i","n"', f'"{native}",']
    assert json.loads(written(_output.write_json, table)) == {"i": native, "n": None}
    assert native in written(_output.write_table, table).decode("utf-8")


def test_an_empty_map_beside_intervals_prints_as_a_map():
    field = pa.field("m", pa.map_(pa.string(), pa.month_day_nano_interval()))
    array = pa.array([[], [("k", pa.MonthDayNano([1, 0, 0]))], None], field.type)
    assert ladybug4j.interval_value_texts(array, field) == ["{}", "{k=1 month}", None]


def test_an_interval_from_to_pylist_prints_the_same_text():
    assert _values._text(pa.MonthDayNano([1, -2, 3000])) == "1 month -2 days 00:00:00.000003"


def test_columns_without_intervals_keep_their_text_path():
    assert ladybug4j.interval_value_texts(pa.array([1, 2])) is None


class IntervalGridApp(App):
    CSS = "ResultGrid { height: 12; width: 200; }"

    def compose(self) -> ComposeResult:
        yield ResultGrid()


def test_the_grid_draws_interval_cells_as_native_text(interval_database):
    query = "MATCH (n:N) WHERE n.id IN [0, 1, 5] RETURN n.i, n.li, n.si, n.mi, n.ui ORDER BY n.id"
    batches = ladybug4j.Connection(interval_database).execute(query).get_as_arrow().to_batches()
    captured = {int(row[0]): row for row in INTERVAL_CAPTURES["nested-text-N"]["rows"]}
    top = {int(row[0]): row for row in INTERVAL_CAPTURES["top-level-N"]["rows"]}
    wanted = [
        [captured_text(top[key][1]) or "null", *(captured_text(captured[key][c]) or "null" for c in (1, 3, 4, 5))]
        for key in (0, 1, 5)
    ]

    async def scenario() -> None:
        app = IntervalGridApp()
        async with app.run_test(size=(220, 16)) as pilot:
            grid = app.query_one(ResultGrid)
            grid.show_schema(batches[0].schema)
            for batch in batches:
                grid.add_batch(batch)
            await pilot.pause()
            assert [[grid._cell(row, column)[0] for column in range(5)] for row in range(3)] == wanted

    asyncio.run(asyncio.wait_for(scenario(), 30))


def test_the_table_writer_writes_each_batch_as_it_arrives() -> None:
    schema = pa.schema([("name", pa.large_string())])
    out = io.BytesIO()
    writer = _output.open_writer("table", schema, out)
    writer.write_batch(pa.record_batch([pa.array(["ab"], pa.large_string())], schema=schema))
    assert out.getvalue().decode("utf-8").splitlines() == ["name", "----", "ab"]
    writer.write_batch(pa.record_batch([pa.array(["abcdefg"], pa.large_string())], schema=schema))
    writer.close()
    assert out.getvalue().decode("utf-8").splitlines() == ["name", "----", "ab", "abcdefg"]
