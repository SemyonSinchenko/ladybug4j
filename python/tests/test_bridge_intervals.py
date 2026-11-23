"""Bridge stress for INTERVAL results, top-level and nested: release order, foreign threads, garbage
collection, exit with live arrays, cancellation, and the export range failure.

Every case uses a fixed seed and a bounded number of iterations, and ends with the live-export
count and CLIENT_RESULTS current bytes at their baselines; the exit case checks the child's exit.
"""

from __future__ import annotations

import gc
import random
import threading
import time

import _child
import pyarrow as pa
import pytest

import ladybug4j
from conftest import BULK_DB, client_results
from ladybug4j import _bridge

BULK_ROWS = 131_080
TOP_LEVEL = "MATCH (b:bulk) RETURN b.id, interval('1 month 2 days 00:00:03') AS i"
NESTED = (
    "MATCH (b:bulk) RETURN [interval('1 day'), interval('2 days')] AS l, {a: interval('3 days'), b: b.id} AS s, "
    "map(['k'], [interval('4 days')]) AS m, union_value(u := interval('5 days')) AS u"
)
QUERIES = pytest.mark.parametrize("query", [TOP_LEVEL, NESTED], ids=["top-level", "nested"])
LAST_ID = BULK_ROWS - 1
TOO_LARGE = "interval('3000000 hours')"
LATE_FAILURES = pytest.mark.parametrize(
    "query",
    [
        f"MATCH (b:bulk) RETURN CASE WHEN b.id = {LAST_ID} THEN {TOO_LARGE} ELSE interval('1 day') END AS i "
        "ORDER BY b.id",
        f"MATCH (b:bulk) RETURN CASE WHEN b.id = {LAST_ID} THEN [{TOO_LARGE}] ELSE [interval('1 day')] END AS i "
        "ORDER BY b.id",
    ],
    ids=["top-level", "nested"],
)
RANGE_CODE = "LBJ-main-arrow-export-interval-range"
ITERATIONS = 10


@pytest.fixture(scope="module")
def bulk(jvm):
    with ladybug4j.Database(BULK_DB) as database:
        yield database


def baselines(database) -> tuple[int, int]:
    gc.collect()
    return _bridge.live_export_count(), client_results(database)[0]


def read_batches(result: ladybug4j.QueryResult) -> list[pa.RecordBatch]:
    batches = []
    while (batch := result._state._read_next()) is not None:
        batches.append(batch)
    result._state.ended = True
    return batches


def assert_interval_values(batch: pa.RecordBatch) -> None:
    """Reads one interval of ``batch``, so a released buffer would not go unnoticed."""
    for column in batch.columns:
        if pa.types.is_interval(column.type):
            assert ladybug4j.python_values(column.slice(0, 1)) == ["1 month 2 days 00:00:03"]
        elif pa.types.is_list(column.type) or pa.types.is_large_list(column.type):
            assert ladybug4j.python_values(column.slice(0, 1)) == [["1 day", "2 days"]]


@QUERIES
def test_arrays_and_stream_released_in_random_order(bulk, query):
    rng = random.Random(14401)
    baseline = baselines(bulk)
    connection = ladybug4j.Connection(bulk)
    for _ in range(ITERATIONS):
        result = connection.execute(query)
        batches = read_batches(result)
        assert len(batches) > 2
        assert sum(batch.num_rows for batch in batches) == BULK_ROWS
        owners: list = [*batches, result]
        del batches
        rng.shuffle(owners)
        while owners:
            owner = owners.pop()
            if owner is result:
                result.close()
            else:
                assert_interval_values(owner)
            del owner
        del result
        assert baselines(bulk) == baseline


@pytest.mark.parametrize("stream_first", [True, False], ids=["stream-first", "arrays-first"])
@QUERIES
def test_arrays_released_in_reverse_order(bulk, query, stream_first):
    baseline = baselines(bulk)
    connection = ladybug4j.Connection(bulk)
    result = connection.execute(query)
    batches = read_batches(result)
    if stream_first:
        result.close()
    while batches:
        assert_interval_values(batches[-1])
        batches.pop()
    result.close()
    del result
    assert baselines(bulk) == baseline


@QUERIES
def test_arrays_released_from_foreign_threads(bulk, jvm, query):
    rng = random.Random(14402)
    baseline = baselines(bulk)
    connection = ladybug4j.Connection(bulk)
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
            assert not thread.is_alive()
        assert baselines(bulk) == baseline


@QUERIES
def test_arrays_released_only_by_garbage_collection(bulk, query):
    baseline = baselines(bulk)
    connection = ladybug4j.Connection(bulk)
    for _ in range(ITERATIONS):
        table = connection.execute(query).get_as_arrow()
        chunks = table.column(0).chunks
        cycle = [table, chunks]
        cycle.append(cycle)
        del table, chunks, cycle
        assert baselines(bulk) == baseline


def cancel_quietly(result: ladybug4j.QueryResult) -> None:
    try:
        result._state._cancel()
    except ladybug4j.Ladybug4jError as error:
        # A read that ended first closed the handle.
        assert error.code == "LBJ-client-stale-handle", error


@QUERIES
def test_cancellation_during_a_batch_read(bulk, query):
    rng = random.Random(14404)
    baseline = baselines(bulk)
    connection = ladybug4j.Connection(bulk)
    outcomes = set()
    for _ in range(ITERATIONS):
        result = connection.execute(query)
        canceller = threading.Timer(rng.uniform(0, 0.01), cancel_quietly, args=(result,))
        canceller.start()
        try:
            result.get_as_arrow()
            outcomes.add("completed")
        except ladybug4j.QueryCancelledError as error:
            assert error.code == "LBJ-processor-execution-cancelled"
            outcomes.add("cancelled")
        canceller.join(10)
        assert not canceller.is_alive()
        del result
        assert baselines(bulk) == baseline
    assert outcomes


@pytest.mark.parametrize(
    "query",
    [f"RETURN {TOO_LARGE} AS i", f"RETURN [{TOO_LARGE}] AS i", f"RETURN {{a: {TOO_LARGE}}} AS i"],
    ids=["top-level", "list", "struct"],
)
def test_the_range_failure_raises_its_code_in_plain_words(bulk, query):
    baseline = baselines(bulk)
    with pytest.raises(ladybug4j.Ladybug4jError) as raised:
        ladybug4j.Connection(bulk).execute(query).get_as_arrow()
    error = raised.value
    assert error.code == RANGE_CODE
    assert error.message == "An interval's time part is too large to export; the limit is about 292 years."
    assert error.__cause__ is None
    del raised, error
    assert baselines(bulk) == baseline


@LATE_FAILURES
def test_a_range_failure_in_a_later_batch_keeps_earlier_arrays(bulk, query):
    rng = random.Random(14405)
    baseline = baselines(bulk)
    connection = ladybug4j.Connection(bulk)
    for _ in range(ITERATIONS):
        result = connection.execute(query)
        kept = []
        with pytest.raises(ladybug4j.Ladybug4jError) as raised:
            while (batch := result._state._read_next()) is not None:
                kept.append(batch)
        assert raised.value.code == RANGE_CODE
        del raised
        batch = None
        assert len(kept) > 1
        result.close()
        del result
        rng.shuffle(kept)
        while kept:
            values = ladybug4j.python_values(kept.pop().column(0).slice(0, 1))
            assert values in (["1 day"], [["1 day"]])
        assert baselines(bulk) == baseline


EXIT_WITH_LIVE_ARRAYS = """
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
def test_interpreter_exit_with_live_arrays_is_clean(tmp_path, query):
    began = time.monotonic()
    for run in range(3):
        logs = tmp_path / f"run-{run}"
        outcome = _child.run(EXIT_WITH_LIVE_ARRAYS, str(logs), str(BULK_DB), query)
        assert outcome.returncode == 0, outcome
        assert outcome.stderr == "", outcome
        assert outcome.stdout.strip() == str(2 * BULK_ROWS)
        assert not list(logs.rglob("hs_err_pid*.log"))
    assert time.monotonic() - began < 90
