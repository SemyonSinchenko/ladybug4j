"""Java calls without the GIL, threads on one connection, and Ctrl-C as cancellation."""

from __future__ import annotations

import threading
import time
from pathlib import Path

import _child
import pytest

import ladybug4j
from _blocking import BlockedDatabase
from conftest import BENCHMARK_DB, BULK_DB, SMOKE_QUERY, SMOKE_ROWS

TESTS = str(Path(__file__).parent)
BULK_QUERY = "MATCH (b:bulk) RETURN b.id"


def test_other_threads_progress_while_a_query_waits_in_java(jvm):
    blocked = BlockedDatabase(BULK_DB, memory_wait_seconds=20)
    try:
        connection = ladybug4j.Connection(blocked.database)
        counter = [0]
        stop = threading.Event()

        def count():
            while not stop.is_set():
                counter[0] += 1

        counting = threading.Thread(target=count)
        counting.start()
        blocked.fill()
        blocked.release_after(1.5)
        began, before = time.monotonic(), counter[0]
        result = connection.execute(BULK_QUERY)
        elapsed, advanced = time.monotonic() - began, counter[0] - before
        stop.set()
        counting.join(10)
        assert elapsed >= 1.0
        assert advanced > 10_000, f"the counter advanced {advanced} times in {elapsed:.2f} s"
        assert result.get_as_arrow().num_rows == 131_080
    finally:
        blocked.close()


def test_four_threads_execute_on_one_connection(jvm):
    with ladybug4j.Database(BENCHMARK_DB) as database:
        connection = ladybug4j.Connection(database)
        results: list = [None] * 4
        start = threading.Barrier(4)

        def work(index: int) -> None:
            start.wait(10)
            table = connection.execute(SMOKE_QUERY).get_as_arrow()
            results[index] = [tuple(row.values()) for row in table.to_pylist()]

        threads = [threading.Thread(target=work, args=(index,)) for index in range(4)]
        for thread in threads:
            thread.start()
        for thread in threads:
            thread.join(30)
        assert results == [SMOKE_ROWS] * 4


INTERRUPT_IN_EXECUTE = """
    import gc, json, sys, time
    sys.path.insert(0, sys.argv[1])
    import ladybug4j
    from ladybug4j import _bridge
    from _blocking import BlockedDatabase
    from conftest import client_results
    ladybug4j.start(log_directory=sys.argv[2])
    blocked = BlockedDatabase(sys.argv[3], memory_wait_seconds=5)
    connection = ladybug4j.Connection(blocked.database)
    baseline = _bridge.live_export_count()
    blocked.fill()
    print("READY", flush=True)
    began = time.monotonic()
    try:
        connection.execute("MATCH (b:bulk) RETURN b.id")
        outcome = "returned"
    except KeyboardInterrupt:
        outcome = "KeyboardInterrupt"
    elapsed = time.monotonic() - began
    blocked.release()
    gc.collect()
    holders = [h for h in client_results(blocked.database)[1] if h != "test-hog"]
    print(json.dumps({"outcome": outcome, "elapsed": elapsed, "holders": holders,
                      "live": _bridge.live_export_count() - baseline}))
    blocked.close()
    """


def test_ctrl_c_during_execute_cancels_the_query(tmp_path):
    child = _child.start(INTERRUPT_IN_EXECUTE, TESTS, str(tmp_path), str(BULK_DB))
    child.wait_for_line("READY")
    time.sleep(0.5)
    child.interrupt()
    report = _child.report(child.finish())
    assert report["outcome"] == "KeyboardInterrupt"
    assert report["elapsed"] < 30
    assert report["holders"] == [] and report["live"] == 0


INTERRUPT_IN_READ = """
    import gc, json, sys, time
    sys.path.insert(0, sys.argv[1])
    import jpype
    import ladybug4j
    from ladybug4j import _bridge, connection as connection_module
    from conftest import client_results
    ladybug4j.start(log_directory=sys.argv[2])

    class SlowSecondBatch:
        # The second batch takes 5 s in Java, which holds no GIL, like a slow producer.
        def __init__(self, reader):
            self.reader, self.schema, self.reads = reader, reader.schema, 0
        def read_next_batch(self):
            self.reads += 1
            if self.reads == 2:
                print("READY", flush=True)
                jpype.JClass("java.lang.Thread").sleep(5000)
            return self.reader.read_next_batch()
        def close(self):
            self.reader.close()

    real_export = connection_module._export
    connection_module._export = lambda session, handle: SlowSecondBatch(real_export(session, handle))
    database = ladybug4j.Database(sys.argv[3])
    baseline = _bridge.live_export_count()
    result = ladybug4j.Connection(database).execute("MATCH (b:bulk) RETURN b.id")
    began = time.monotonic()
    try:
        result.get_as_arrow()
        outcome = "returned"
    except KeyboardInterrupt:
        outcome = "KeyboardInterrupt"
    elapsed = time.monotonic() - began
    gc.collect()
    print(json.dumps({"outcome": outcome, "elapsed": elapsed, "holders": client_results(database)[1],
                      "live": _bridge.live_export_count() - baseline}))
    database.close()
    """


@pytest.mark.parametrize("read", ["get_as_arrow", "read_next_batch"])
def test_ctrl_c_during_a_batch_read_releases_the_stream(tmp_path, read):
    script = INTERRUPT_IN_READ.replace("result.get_as_arrow()", "result.read_next_batch(); result.read_next_batch()")
    child = _child.start(script if read == "read_next_batch" else INTERRUPT_IN_READ, TESTS, str(tmp_path), str(BULK_DB))
    child.wait_for_line("READY")
    time.sleep(0.5)
    child.interrupt()
    report = _child.report(child.finish())
    assert report["outcome"] == "KeyboardInterrupt"
    assert report["elapsed"] < 30
    assert report["holders"] == [] and report["live"] == 0


def test_a_query_that_ignores_the_cancel_raises_the_cancel_timeout(tmp_path):
    child = _child.start(
        """
        import json, threading
        from ladybug4j import _interrupt
        from ladybug4j.errors import Ladybug4jError
        _interrupt.CANCEL_WAIT_SECONDS = 1
        cancels = []
        print("READY", flush=True)
        try:
            _interrupt.call(threading.Event().wait, lambda: cancels.append(1))
            code = None
        except Ladybug4jError as error:
            code = error.code
        print(json.dumps({"code": code, "cancels": len(cancels)}))
        """
    )
    child.wait_for_line("READY")
    time.sleep(0.5)
    child.interrupt()
    assert _child.report(child.finish()) == {"code": "LBJ-python-cancel-timeout", "cancels": 1}


def test_off_the_main_thread_the_call_runs_directly():
    from ladybug4j import _interrupt

    seen = []
    thread = threading.Thread(target=lambda: seen.append(_interrupt.call(threading.current_thread, lambda: None)))
    thread.start()
    thread.join(10)
    assert seen == [thread]


@pytest.mark.parametrize("error", [ValueError("worker failure"), KeyError("k")])
def test_a_worker_failure_reaches_the_caller_unchanged(error):
    from ladybug4j import _interrupt

    def fail():
        raise error

    with pytest.raises(type(error)) as raised:
        _interrupt.call(fail, lambda: None)
    assert raised.value is error
