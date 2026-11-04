"""Bridge stress with query-produced LIST and ARRAY columns: native-scanned lists of the
``scan-list-db`` fixture and lists built by expressions, released stream-first and in reverse,
from foreign threads, by garbage collection, during cancellation, after their database closed,
and at interpreter exit. Every case ends with the live-export count and CLIENT_RESULTS current
bytes back at their baselines.
"""

from __future__ import annotations

import datetime
import gc
import json
import random
import threading

import _child
import pytest

import ladybug4j
from conftest import REPOSITORY, client_results
from ladybug4j import _bridge

LIST_DB = REPOSITORY / "fixtures/native-v49/node-scan/scan-list-db/scan-list-db"
EXPECTED = REPOSITORY / "fixtures/native-v49/node-scan/scan-list-db/expected-values.json"
SCAN = "MATCH (n:L) RETURN n.id, n.li, n.lb, n.ld, n.as2, n.lll ORDER BY n.id"
ITERATIONS = 10


@pytest.fixture(scope="module")
def lists(jvm):
    with ladybug4j.Database(LIST_DB) as database:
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


def dates(values):
    epoch = datetime.date(1970, 1, 1)
    return None if values is None else [None if v is None else epoch + datetime.timedelta(days=v) for v in values]


def test_scanned_lists_and_arrays_keep_schema_nulls_and_values(lists, expected):
    baseline = baselines(lists)
    connection = ladybug4j.Connection(lists)
    table = connection.execute(SCAN).get_as_arrow()
    assert str(table.schema.field(1).type) == "list<l: int64>"
    assert str(table.schema.field(2).type) == "list<l: bool>"
    assert str(table.schema.field(3).type) == "list<l: date32[day]>"
    assert str(table.schema.field(4).type) == "fixed_size_list<l: string>[2]"
    assert str(table.schema.field(5).type) == "list<l: list<l: int64>>"
    assert table.num_rows == 3000
    columns = table.to_pydict()
    names = list(columns)
    for row, want in enumerate(expected):
        assert columns[names[0]][row] == want["id"]
        assert columns[names[1]][row] == want["li"]
        assert columns[names[2]][row] == want["lb"]
        assert columns[names[3]][row] == dates(want["ld"])
        assert columns[names[4]][row] == want["as2"]
        assert columns[names[5]][row] == want["lll"]
    del table, columns
    assert baselines(lists) == baseline


def test_expression_lists_export_as_list_and_fixed_size_list(lists):
    baseline = baselines(lists)
    connection = ladybug4j.Connection(lists)
    table = connection.execute("RETURN [1, NULL], array_value('a', 'b'), [[1], [2]], [true, NULL]").get_as_arrow()
    assert [str(field.type) for field in table.schema] == [
        "list<l: int64>",
        "fixed_size_list<l: string>[2]",
        "list<l: list<l: int64>>",
        "list<l: bool>",
    ]
    assert table.to_pylist() == [
        {
            table.schema.field(0).name: [1, None],
            table.schema.field(1).name: ["a", "b"],
            table.schema.field(2).name: [[1], [2]],
            table.schema.field(3).name: [True, None],
        }
    ]
    del table
    assert baselines(lists) == baseline


@pytest.mark.parametrize("stream_first", [True, False])
def test_stream_first_and_reverse_array_release(lists, stream_first):
    baseline = baselines(lists)
    connection = ladybug4j.Connection(lists)
    for _ in range(ITERATIONS):
        result = connection.execute(SCAN)
        batches = read_batches(result)
        assert batches
        assert client_results(lists)[0] > baseline[1]
        if stream_first:
            result.close()
        while batches:
            assert client_results(lists)[0] > baseline[1], "held until the final release"
            batches.pop()
        if not stream_first:
            result.close()
        del result
        assert baselines(lists) == baseline


def test_list_arrays_released_from_foreign_threads(lists):
    rng = random.Random(10901)
    baseline = baselines(lists)
    connection = ladybug4j.Connection(lists)
    for _ in range(ITERATIONS):
        with connection.execute(SCAN) as result:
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
        assert baselines(lists) == baseline


def test_list_arrays_released_only_by_garbage_collection(lists):
    baseline = baselines(lists)
    connection = ladybug4j.Connection(lists)
    for _ in range(ITERATIONS):
        table = connection.execute(SCAN).get_as_arrow()
        chunks = table.column(5).chunks
        cycle = [table, chunks]
        cycle.append(cycle)
        del table, chunks, cycle
        assert baselines(lists) == baseline


def test_cancelling_a_list_stream_keeps_its_read_arrays(lists, expected):
    baseline = baselines(lists)
    connection = ladybug4j.Connection(lists)
    for _ in range(ITERATIONS):
        result = connection.execute(SCAN)
        first = result._state._read_next()
        try:
            result._state._cancel()
        except ladybug4j.Ladybug4jError as error:
            assert error.code == "LBJ-client-stale-handle", error
        result.close()
        del result
        assert first.column(1).to_pylist()[:3] == [row["li"] for row in expected[:3]]
        del first
        assert baselines(lists) == baseline


def test_list_arrays_outlive_their_database(jvm, expected):
    live = _bridge.live_export_count()
    database = ladybug4j.Database(LIST_DB)
    connection = ladybug4j.Connection(database)
    with connection.execute(SCAN) as result:
        batches = read_batches(result)
    database.close()
    lll = [value for batch in batches for value in batch.column(5).to_pylist()]
    assert lll == [row["lll"] for row in expected]
    del batches, lll
    gc.collect()
    assert _bridge.live_export_count() == live


EXIT_WITH_LIVE_LIST_ARRAYS = """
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


def test_interpreter_exit_with_live_list_arrays_is_clean(tmp_path):
    logs = tmp_path / "list-exit"
    outcome = _child.run(EXIT_WITH_LIVE_LIST_ARRAYS, str(logs), str(LIST_DB), SCAN)
    assert outcome.returncode == 0, outcome
    assert outcome.stderr == "", outcome
    assert outcome.stdout.strip() == str(2 * 3000)
    assert not list(logs.rglob("hs_err_pid*.log"))
