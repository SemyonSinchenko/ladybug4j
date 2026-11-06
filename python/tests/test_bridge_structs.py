"""Bridge stress with query-produced STRUCT, MAP and UNION columns: native-scanned values of the
``scan-struct-db`` fixture and values built by expressions, released stream-first and in reverse,
from foreign threads, by garbage collection, during cancellation, after their database closed,
and at interpreter exit. Every case ends with the live-export count and CLIENT_RESULTS current
bytes back at their baselines. A map with a null key fails its batch with native's text.
"""

from __future__ import annotations

import gc
import json
import random
import threading

import _child
import pytest

import ladybug4j
from conftest import REPOSITORY, client_results
from ladybug4j import _bridge

STRUCT_DB = REPOSITORY / "fixtures/native-v49/node-scan/scan-struct-db/scan-struct-db"
EXPECTED = REPOSITORY / "fixtures/native-v49/node-scan/scan-struct-db/expected-values.json"
SCAN = "MATCH (s:S) RETURN s.id, s.st, s.mpl, s.u, s.u2, s.strs ORDER BY s.id"
# The same column positions built by expressions: column 2 a map, column 3 a union.
BUILT = (
    "MATCH (s:S) RETURN s.id, {a: s.id, b: s.strs.s1}, map([s.id], [s.strs.s2]),"
    " union_value(n := s.id), s.u2, s.strs ORDER BY s.id"
)
QUERIES = pytest.mark.parametrize("query", [SCAN, BUILT], ids=["scanned", "built"])
ITERATIONS = 10


@pytest.fixture(scope="module")
def structs(jvm):
    with ladybug4j.Database(STRUCT_DB) as database:
        yield database


@pytest.fixture(scope="module")
def expected():
    document = json.loads(EXPECTED.read_text(encoding="utf-8"))
    columns = document["columns"]
    return [dict(zip(columns, row)) for row in document["rows"]]


def baselines(database) -> tuple[int, int]:
    gc.collect()
    return _bridge.live_export_count(), client_results(database)[0]


def read_batches(result: ladybug4j.QueryResult) -> list:
    batches = []
    while (batch := result._state._read_next()) is not None:
        batches.append(batch)
    result._state.ended = True
    return batches


def as_struct(values, names):
    """A captured struct, a list of field values, in pyarrow's dict form."""
    return None if values is None else dict(zip(names, values))


def as_map(entries):
    """A captured map, a list of [key, value] pairs, in pyarrow's list-of-tuples form."""
    return None if entries is None else [tuple(entry) for entry in entries]


def as_union(value):
    """A captured union, {tag, value}, as pyarrow reads it: the active member's value."""
    return None if value is None else value["value"]


def expected_map(row, query):
    """Column 2 of ``query`` for one fixture row."""
    if query == SCAN:
        return as_map(row["mpl"])
    strs = row["strs"]
    return [(row["id"], None if strs is None else strs[1])]


def expected_union(row, query):
    """Column 3 of ``query`` for one fixture row."""
    return as_union(row["u"]) if query == SCAN else row["id"]


def test_scanned_structs_maps_and_unions_keep_schema_nulls_and_values(structs, expected):
    baseline = baselines(structs)
    connection = ladybug4j.Connection(structs)
    table = connection.execute(SCAN).get_as_arrow()
    assert str(table.schema.field(1).type) == "struct<a: int64, b: string, c: list<l: int64>>"
    assert str(table.schema.field(2).type) == "map<int64, list<l: string>>"
    assert str(table.schema.field(3).type) == "dense_union<x: int64=0, y: string=1>"
    assert str(table.schema.field(4).type) == "dense_union<a: int64=0, b: int64=1>"
    assert table.num_rows == 3000
    columns = table.to_pydict()
    names = list(columns)
    for row, want in enumerate(expected):
        assert columns[names[0]][row] == want["id"]
        assert columns[names[1]][row] == as_struct(want["st"], ["a", "b", "c"])
        assert columns[names[2]][row] == as_map(want["mpl"])
        assert columns[names[3]][row] == as_union(want["u"])
        assert columns[names[4]][row] == as_union(want["u2"])
        assert columns[names[5]][row] == as_struct(want["strs"], ["s1", "s2", "s3"])
    # Each union row exports its stored tag: row 0 stores member b of UNION(a INT64, b INT64),
    # which native v0.22.1 exports as type 0.
    assert table.column(4).chunk(0).type_codes[0].as_py() == 1
    del table, columns
    assert baselines(structs) == baseline


def test_expression_values_export_as_struct_map_and_union(structs):
    baseline = baselines(structs)
    connection = ladybug4j.Connection(structs)
    table = connection.execute("RETURN {a: 1, b: 'x'} AS s, map(['k'], [1]) AS m, union_value(n := 2) AS u").get_as_arrow()
    assert [str(field.type) for field in table.schema] == [
        "struct<a: int64, b: string>",
        "map<string, int64>",
        "dense_union<n: int64=0>",
    ]
    assert table.to_pylist() == [{"s": {"a": 1, "b": "x"}, "m": [("k", 1)], "u": 2}]
    del table
    assert baselines(structs) == baseline


def test_a_null_map_key_fails_with_native_text(structs):
    baseline = baselines(structs)
    connection = ladybug4j.Connection(structs)
    with pytest.raises(ladybug4j.Ladybug4jError) as failure:
        connection.execute("RETURN map([1, NULL], [2, 3])").get_as_arrow()
    assert failure.value.code == "LBJ-client-arrow-conversion"
    assert "Cannot convert map with null key to Arrow: {1=2, =3}" in str(failure.value)
    assert baselines(structs) == baseline


@QUERIES
@pytest.mark.parametrize("stream_first", [True, False])
def test_stream_first_and_reverse_array_release(structs, stream_first, query):
    baseline = baselines(structs)
    connection = ladybug4j.Connection(structs)
    for _ in range(ITERATIONS):
        result = connection.execute(query)
        batches = read_batches(result)
        assert batches
        assert client_results(structs)[0] > baseline[1]
        if stream_first:
            result.close()
        while batches:
            assert client_results(structs)[0] > baseline[1], "held until the final release"
            batches.pop()
        if not stream_first:
            result.close()
        del result
        assert baselines(structs) == baseline


@QUERIES
def test_struct_arrays_released_from_foreign_threads(structs, query):
    rng = random.Random(11205)
    baseline = baselines(structs)
    connection = ladybug4j.Connection(structs)
    for _ in range(ITERATIONS):
        with connection.execute(query) as result:
            batches = read_batches(result)
        rng.shuffle(batches)
        handoff = [batches[index::4] for index in range(4)]
        del batches
        go = threading.Barrier(4)

        def drop(index: int) -> None:
            go.wait(10)
            handoff[index].clear()

        threads = [threading.Thread(target=drop, args=(index,)) for index in range(4)]
        for thread in threads:
            thread.start()
        for thread in threads:
            thread.join(10)
        assert not any(thread.is_alive() for thread in threads)
        assert baselines(structs) == baseline


@QUERIES
def test_struct_arrays_released_only_by_garbage_collection(structs, query):
    baseline = baselines(structs)
    connection = ladybug4j.Connection(structs)
    for _ in range(ITERATIONS):
        table = connection.execute(query).get_as_arrow()
        chunks = table.column(2).chunks
        cycle = [table, chunks]
        cycle.append(cycle)
        del table, chunks, cycle
        assert baselines(structs) == baseline


@QUERIES
def test_cancelling_a_struct_stream_keeps_its_read_arrays(structs, expected, query):
    baseline = baselines(structs)
    connection = ladybug4j.Connection(structs)
    for _ in range(ITERATIONS):
        result = connection.execute(query)
        first = result._state._read_next()
        try:
            result._state._cancel()
        except ladybug4j.Ladybug4jError as error:
            assert error.code == "LBJ-client-stale-handle", error
        result.close()
        del result
        assert first.column(2).to_pylist()[:3] == [expected_map(row, query) for row in expected[:3]]
        del first
        assert baselines(structs) == baseline


@QUERIES
def test_struct_arrays_outlive_their_database(jvm, expected, query):
    live = _bridge.live_export_count()
    database = ladybug4j.Database(STRUCT_DB)
    connection = ladybug4j.Connection(database)
    with connection.execute(query) as result:
        batches = read_batches(result)
    database.close()
    unions = [value for batch in batches for value in batch.column(3).to_pylist()]
    assert unions == [expected_union(row, query) for row in expected]
    del batches, unions
    gc.collect()
    assert _bridge.live_export_count() == live


EXIT_WITH_LIVE_STRUCT_ARRAYS = """
    import sys
    import ladybug4j
    ladybug4j.start(log_directory=sys.argv[1])
    closed = ladybug4j.Database(sys.argv[2])
    kept = [ladybug4j.Connection(closed).execute(sys.argv[3]).get_as_arrow()]
    closed.close()
    still_open = ladybug4j.Database(sys.argv[2])
    connection = ladybug4j.Connection(still_open)
    kept.append(connection.execute(sys.argv[3]).get_as_arrow())
    unread = connection.execute(sys.argv[3])
    print(sum(table.num_rows for table in kept), flush=True)
    """


@QUERIES
def test_interpreter_exit_with_live_struct_arrays_is_clean(tmp_path, query):
    logs = tmp_path / "struct-exit"
    outcome = _child.run(EXIT_WITH_LIVE_STRUCT_ARRAYS, str(logs), str(STRUCT_DB), query)
    assert outcome.returncode == 0, outcome
    assert outcome.stderr == "", outcome
    assert outcome.stdout.strip() == str(2 * 3000)
    assert not list(logs.rglob("hs_err_pid*.log"))
