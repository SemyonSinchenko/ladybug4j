"""The console command's output writers over in-memory tables."""

from __future__ import annotations

import datetime
import io
import json

import pyarrow as pa
import pyarrow.ipc as pa_ipc
import pytest

from ladybug4j import _output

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
