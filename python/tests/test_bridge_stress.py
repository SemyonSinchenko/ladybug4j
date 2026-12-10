"""Bridge stress: release order, foreign-thread and GC release, cancellation, start twice, and exit.

Every case uses a fixed seed and a bounded number of iterations, and ends with the live-export
count and CLIENT_RESULTS current bytes back at their baselines.
"""

from __future__ import annotations

import gc
import random
import threading
import time

import _child
import pytest

import ladybug4j
from conftest import BENCHMARK_DB, BULK_DB, SMOKE_QUERY, client_results
from ladybug4j import _bridge, _jvm

ITERATIONS = 50
BULK_QUERY = "MATCH (b:bulk) RETURN b.id"
# Every batch of a narrow decimal is widened into an export-owned decimal128 buffer.
WIDENED_QUERY = "MATCH (b:bulk) RETURN CAST(b.id AS DECIMAL(18, 2))"
# A list parameter (change 156.3) of 131,080 values, unwound into the same multi-batch stream.
LIST_QUERY = "UNWIND $p AS x RETURN x"
PARAMETERS = {LIST_QUERY: {"p": list(range(131_080))}}
QUERIES = pytest.mark.parametrize(
    "query", [BULK_QUERY, WIDENED_QUERY, LIST_QUERY], ids=["int64", "widened-decimal", "list-parameter"]
)


@pytest.fixture(scope="module")
def bulk(jvm):
    with ladybug4j.Database(BULK_DB) as database:
        yield database


def baselines(database) -> tuple[int, int]:
    gc.collect()
    return _bridge.live_export_count(), client_results(database)[0]


def read_batches(result: ladybug4j.QueryResult) -> list:
    """The result's batches read one by one, leaving the stream open."""
    batches = []
    while (batch := result._state._read_next()) is not None:
        batches.append(batch)
    result._state.ended = True
    return batches


def logged_problems(log_directory) -> list[str]:
    lines = []
    for name in ("ladybug4j.log", "python.log"):
        path = log_directory / name
        if path.is_file():
            lines += [line for line in path.read_text().splitlines() if " WARNING " in line or " ERROR " in line or " SEVERE " in line]
    return lines


def test_an_ordered_result_keeps_its_order_across_batches_and_workers(jvm):
    with ladybug4j.Database(BULK_DB, threads=4) as database, ladybug4j.Connection(database) as connection:
        baseline = baselines(database)
        result = connection.execute("MATCH (b:bulk) RETURN b.id ORDER BY b.id DESC")
        batches = read_batches(result)
        ids = [value for batch in batches for value in batch.column(0).to_pylist()]
        assert len(batches) > 1
        assert len(ids) == 131_080
        assert ids == sorted(ids, reverse=True)
        del batches
        result.close()
        assert baselines(database) == baseline


@QUERIES
def test_arrays_and_stream_released_in_random_order(bulk, query):
    rng = random.Random(3901)
    baseline = baselines(bulk)
    connection = ladybug4j.Connection(bulk)
    for _ in range(ITERATIONS):
        result = connection.execute(query, PARAMETERS.get(query))
        owners: list = read_batches(result) + [result]
        assert len(owners) > 2
        rng.shuffle(owners)
        while owners:
            owner = owners.pop()
            if owner is result:
                result.close()
            del owner
        del result
        assert baselines(bulk) == baseline


@QUERIES
def test_arrays_released_from_foreign_threads(bulk, jvm, query):
    rng = random.Random(3902)
    baseline = baselines(bulk)
    problems = logged_problems(jvm)
    connection = ladybug4j.Connection(bulk)
    for _ in range(ITERATIONS):
        with connection.execute(query, PARAMETERS.get(query)) as result:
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
        assert baselines(bulk) == baseline
    assert logged_problems(jvm) == problems


@QUERIES
def test_arrays_released_only_by_garbage_collection(bulk, query):
    baseline = baselines(bulk)
    connection = ladybug4j.Connection(bulk)
    for _ in range(ITERATIONS):
        table = connection.execute(query, PARAMETERS.get(query)).get_as_arrow()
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
    rng = random.Random(3904)
    baseline = baselines(bulk)
    connection = ladybug4j.Connection(bulk)
    outcomes = set()
    for _ in range(ITERATIONS):
        result = connection.execute(query, PARAMETERS.get(query))
        canceller = threading.Timer(rng.uniform(0, 0.01), cancel_quietly, args=(result,))
        canceller.start()
        try:
            result.get_as_arrow()
            outcomes.add("completed")
        except ladybug4j.QueryCancelledError as error:
            assert error.code == "LBJ-processor-execution-cancelled"
            outcomes.add("cancelled")
        canceller.join(10)
        del result
        assert baselines(bulk) == baseline
    assert outcomes, "every iteration ended in a defined way"


def test_start_twice_with_other_flags_always_fails_and_never_changes_the_jvm(jvm):
    rng = random.Random(3905)
    configuration = _jvm._state.configuration
    for _ in range(ITERATIONS):
        change = rng.choice(
            [
                {"log_level": "DEBUG"},
                {"jvm_options": ["-Xss4m"]},
                {"log_directory": "other"},
                {"max_memory": configuration.max_memory + (1 << 30)},
            ]
        )
        arguments = {
            "log_directory": configuration.log_directory,
            "log_level": configuration.log_level,
            "jvm_options": configuration.jvm_options,
            "max_memory": configuration.max_memory,
        }
        if rng.random() < 0.5:
            assert ladybug4j.start(**arguments) == "0.1.0"
        with pytest.raises(ladybug4j.JvmError) as raised:
            ladybug4j.start(**{**arguments, **change})
        assert raised.value.code == "LBJ-python-jvm-already-started"
        assert _jvm._state.configuration == configuration
    with ladybug4j.Database(BENCHMARK_DB) as database:
        assert ladybug4j.Connection(database).execute(SMOKE_QUERY).get_as_arrow().num_rows == 11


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


def test_interpreter_exit_with_live_arrays_is_clean(tmp_path):
    began = time.monotonic()
    for run in range(3):
        logs = tmp_path / f"run-{run}"
        outcome = _child.run(EXIT_WITH_LIVE_ARRAYS, str(logs), str(BULK_DB), BULK_QUERY)
        assert outcome.returncode == 0, outcome
        assert outcome.stderr == "", outcome
        assert outcome.stdout.strip() == str(2 * 131_080)
        assert not list(logs.rglob("hs_err_pid*.log"))
    assert time.monotonic() - began < 60


class WaitingReader:
    """Stands in for a result's reader whose next batch is not produced yet.

    A read waits until the query is cancelled and then a seeded delay passes, like a producer
    that notices the cancel late; it counts how often the reader is closed.
    """

    def __init__(self, reader, rng: random.Random) -> None:
        self.reader = reader
        self.schema = reader.schema
        self.cancelled = threading.Event()
        self.late = rng.uniform(0, 0.05)
        self.reading = threading.Event()
        self.closes = 0

    def read_next_batch(self):
        self.reading.set()
        assert self.cancelled.wait(10)
        time.sleep(self.late)
        return self.reader.read_next_batch()

    def close(self) -> None:
        self.closes += 1
        self.reader.close()


def test_close_from_another_thread_during_a_batch_read(bulk, monkeypatch):
    from ladybug4j import _interrupt

    rng = random.Random(3906)
    baseline = baselines(bulk)
    connection = ladybug4j.Connection(bulk)
    outcomes = set()
    for _ in range(ITERATIONS):
        # A short close wait makes some closes leave the reader to the reading thread.
        monkeypatch.setattr(_interrupt, "CANCEL_WAIT_SECONDS", rng.choice([0.001, 0.02, 5.0]))
        result = connection.execute(BULK_QUERY)
        state = result._state
        waiting = WaitingReader(state.reader, rng)
        state.reader = waiting
        real_cancel = state._cancel

        def cancel(real_cancel=real_cancel, waiting=waiting):
            real_cancel()
            waiting.cancelled.set()

        state._cancel = cancel
        read_outcome: list = []

        def read(result=result, read_outcome=read_outcome):
            try:
                read_outcome.append(result.read_next_batch())
            except ladybug4j.QueryCancelledError as error:
                read_outcome.append(error.code)

        reader_thread = threading.Thread(target=read)
        reader_thread.start()
        if rng.random() < 0.8:
            assert waiting.reading.wait(10)
        closer = threading.Thread(target=result.close)
        closer.start()
        closer.join(30)
        reader_thread.join(30)
        assert not closer.is_alive() and not reader_thread.is_alive()
        [outcome] = read_outcome
        assert outcome == "LBJ-processor-execution-cancelled" or outcome is not None, outcome
        outcomes.add("batch" if not isinstance(outcome, str) else "cancelled")
        assert waiting.closes == 1
        assert state.reader is None
        if state.close_pending:
            outcomes.add("handed off")
        del result, state, waiting, read_outcome, outcome, cancel, read, reader_thread, closer
        assert baselines(bulk) == baseline
    assert {"cancelled", "handed off"} <= outcomes, outcomes


def test_interrupt_racing_the_start_of_execute(bulk):
    rng = random.Random(3907)
    baseline = baselines(bulk)
    connection = ladybug4j.Connection(bulk)
    outcomes = set()
    for _ in range(ITERATIONS):
        interrupter = threading.Timer(rng.uniform(0, 0.005), connection.interrupt)
        interrupter.start()
        try:
            rows = connection.execute(BULK_QUERY).get_as_arrow().num_rows
            assert rows == 131_080
            outcomes.add("completed")
        except ladybug4j.QueryCancelledError as error:
            assert error.code == "LBJ-processor-execution-cancelled"
            outcomes.add("cancelled")
        interrupter.join(10)
        assert baselines(bulk) == baseline
    # The seeded delays reach both sides of the race; later queries still run.
    assert outcomes == {"cancelled", "completed"}
    assert connection.execute(BULK_QUERY).get_as_arrow().num_rows == 131_080


def test_batches_released_from_foreign_threads_after_interrupt(bulk):
    rng = random.Random(3908)
    baseline = baselines(bulk)
    connection = ladybug4j.Connection(bulk)
    for _ in range(ITERATIONS):
        result = connection.execute(BULK_QUERY)
        batches = [result.read_next_batch() for _ in range(rng.randint(1, 3))]
        connection.interrupt()
        with pytest.raises(ladybug4j.QueryCancelledError):
            while result.read_next_batch() is not None:
                pass
        del result
        handoff = [batches[index::2] for index in range(2)]
        del batches
        go = threading.Barrier(2)

        def drop(index: int) -> None:
            go.wait(10)
            handoff[index].clear()

        threads = [threading.Thread(target=drop, args=(index,)) for index in range(2)]
        for thread in threads:
            thread.start()
        for thread in threads:
            thread.join(10)
        assert baselines(bulk) == baseline
