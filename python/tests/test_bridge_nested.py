"""Bridge stress with nested Arrow arrays: list, fixed-size list, struct, and dense union columns.

SQL still rejects nested types, so the arrays come from the Java test-support producer
``NestedTestStreams``, which builds result batches internally and exports them like a query
result. It is not in the vendored jar: ``_test_classes`` puts the ``pythonTest`` task's copy of
its classes on the test JVM's class path. Every case uses a fixed seed and ends with the live-export count and CLIENT_RESULTS
current bytes back at their baselines.
"""

from __future__ import annotations

import gc
import os
import random
import threading
from pathlib import Path

import _child
import _test_classes
import jpype
import pyarrow as pa
import pytest

import ladybug4j
from conftest import BULK_DB, client_results
from ladybug4j import _bridge, _stream

ROWS = 2_048
BATCHES = 6
ITERATIONS = 20
HOOK = "io.github.semyonsinchenko.ladybug4j.main.client.NestedTestStreams"


HOOK_CLASS = _test_classes.directory() / (HOOK.replace(".", "/") + ".class")
# Under `make python-test` the classes are always there; a bare pytest run may lack them.
pytestmark = pytest.mark.skipif(
    not HOOK_CLASS.is_file() and _test_classes.VARIABLE not in os.environ,
    reason="the Java test-support classes are missing; run through `make python-test`",
)


@pytest.fixture(scope="module")
def bulk(jvm):
    with ladybug4j.Database(BULK_DB) as database:
        yield database


def baselines(database) -> tuple[int, int]:
    gc.collect()
    return _bridge.live_export_count(), client_results(database)[0]


def nested_reader(database, batches: int = BATCHES) -> pa.RecordBatchReader:
    session = database._require_open()
    hook = jpype.JClass(HOOK)
    return _stream.import_filled(lambda address: hook.export(session._java, address, batches, ROWS))


def expected_row(r: int) -> dict:
    return {
        "id": r,
        "ints": None if r % 5 == 4 else [10 * r + k for k in range(r % 4)],
        "pair": None if r % 7 == 6 else {"flag": None if r % 3 == 0 else r % 2 == 0, "items": [r + k for k in range(r % 3)]},
        "choice": (None if r % 11 == 10 else r) if r % 2 == 0 else f"s{r}",
        "words": None if r % 6 == 5 else [f"w{r}", None if r % 4 == 0 else f"x{r}"],
    }


def test_nested_arrays_carry_their_schema_and_values(bulk):
    baseline = baselines(bulk)
    reader = nested_reader(bulk, 2)
    assert str(reader.schema.field("ints").type) == "list<l: int64>"
    assert str(reader.schema.field("words").type) == "fixed_size_list<l: string>[2]"
    assert str(reader.schema.field("pair").type) == "struct<flag: bool, items: list<l: int64>>"
    assert str(reader.schema.field("choice").type) == "dense_union<i: int64=0, s: string=1>"
    table = reader.read_all()
    assert table.num_rows == 2 * ROWS
    assert table.to_pylist() == [expected_row(r) for r in range(2 * ROWS)]
    del table, reader
    assert baselines(bulk) == baseline


@pytest.mark.parametrize("stream_first", [True, False])
def test_stream_first_and_reverse_array_release(bulk, stream_first):
    baseline = baselines(bulk)
    for _ in range(ITERATIONS // 4):
        reader = nested_reader(bulk)
        batches = [reader.read_next_batch() for _ in range(BATCHES)]
        assert _bridge.live_export_count() == baseline[0] + 1 + BATCHES
        assert client_results(bulk)[0] > baseline[1]
        if stream_first:
            reader.close()
            del reader
        while batches:
            assert client_results(bulk)[0] > baseline[1], "held until the final release"
            batches.pop()
        if not stream_first:
            reader.close()
            del reader
        assert baselines(bulk) == baseline


def test_nested_arrays_released_from_foreign_threads(bulk):
    rng = random.Random(10801)
    baseline = baselines(bulk)
    for _ in range(ITERATIONS):
        reader = nested_reader(bulk)
        batches = list(reader)
        del reader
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
        assert baselines(bulk) == baseline


def test_nested_arrays_released_only_by_garbage_collection(bulk):
    baseline = baselines(bulk)
    for _ in range(ITERATIONS):
        table = nested_reader(bulk).read_all()
        chunks = table.column("pair").chunks
        cycle = [table, chunks]
        cycle.append(cycle)
        del table, chunks, cycle
        assert baselines(bulk) == baseline


def test_cancelling_a_nested_stream_keeps_its_read_arrays(bulk):
    rng = random.Random(10802)
    baseline = baselines(bulk)
    for _ in range(ITERATIONS):
        reader = nested_reader(bulk)
        taken = [reader.read_next_batch() for _ in range(rng.randint(1, BATCHES - 1))]
        reader.close()
        del reader
        assert _bridge.live_export_count() == baseline[0] + len(taken)
        first = len(taken[0]) if taken else 0
        assert taken[0].column(1).to_pylist()[:3] == [expected_row(r)["ints"] for r in range(3)]
        assert first == ROWS
        del taken
        assert baselines(bulk) == baseline


def test_nested_arrays_outlive_their_database(jvm):
    live = _bridge.live_export_count()
    database = ladybug4j.Database(BULK_DB)
    reader = nested_reader(database)
    batches = [reader.read_next_batch() for _ in range(3)]
    reader.close()
    del reader
    database.close()
    rows = [row for batch in batches for row in batch.to_pylist()]
    assert rows == [expected_row(r) for r in range(3 * ROWS)]
    del batches, rows
    gc.collect()
    assert _bridge.live_export_count() == live


EXIT_WITH_LIVE_NESTED_ARRAYS = """
    import sys
    sys.path.insert(0, sys.argv[4])
    import _test_classes
    _test_classes.install()
    import jpype
    import ladybug4j
    from ladybug4j import _stream
    ladybug4j.start(log_directory=sys.argv[1])
    hook = jpype.JClass(sys.argv[3])

    def nested(database):
        session = database._require_open()
        return _stream.import_filled(lambda address: hook.export(session._java, address, 4, 2048))

    closed = ladybug4j.Database(sys.argv[2])
    kept = [nested(closed).read_all()]
    closed.close()
    still_open = ladybug4j.Database(sys.argv[2])
    kept.append(nested(still_open).read_all())
    unread = nested(still_open)
    print(sum(table.num_rows for table in kept), flush=True)
    """


def test_interpreter_exit_with_live_nested_arrays_is_clean(tmp_path):
    logs = tmp_path / "nested-exit"
    tests = str(Path(__file__).resolve().parent)
    outcome = _child.run(EXIT_WITH_LIVE_NESTED_ARRAYS, str(logs), str(BULK_DB), HOOK, tests)
    assert outcome.returncode == 0, outcome
    assert outcome.stderr == "", outcome
    assert outcome.stdout.strip() == str(2 * 4 * ROWS)
    assert not list(logs.rglob("hs_err_pid*.log"))
