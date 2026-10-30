"""Explicit shutdown and Ctrl-C on an idle JVM, each in a fresh child interpreter."""

from __future__ import annotations

import _child

from conftest import BENCHMARK_DB, SMOKE_QUERY


def test_shutdown_with_a_live_table_is_refused_and_the_table_stays_readable(tmp_path):
    outcome = _child.run(
        """
        import json, sys
        import ladybug4j
        ladybug4j.start(log_directory=sys.argv[1])
        with ladybug4j.Database(sys.argv[2]) as db:
            table = ladybug4j.Connection(db).execute(sys.argv[3]).get_as_arrow()
        before = table.to_pylist()
        try:
            ladybug4j.shutdown()
            code, message = None, None
        except ladybug4j.Ladybug4jError as error:
            code, message = error.code, error.message
        print(json.dumps({"code": code, "message": message, "same": table.to_pylist() == before}))
        """,
        str(tmp_path),
        str(BENCHMARK_DB),
        SMOKE_QUERY,
    )
    report = _child.report(outcome)
    assert report["code"] == "LBJ-python-shutdown-refused"
    assert "exported Arrow streams or arrays are still alive" in report["message"]
    assert report["same"] is True


def test_shutdown_after_release_succeeds_and_later_opens_fail(tmp_path):
    outcome = _child.run(
        """
        import gc, json, sys, time
        import ladybug4j
        ladybug4j.start(log_directory=sys.argv[1])
        db = ladybug4j.Database(sys.argv[2])
        try:
            ladybug4j.shutdown()
            open_refused = None
        except ladybug4j.Ladybug4jError as error:
            open_refused = [error.code, error.message]
        with db:
            rows = ladybug4j.Connection(db).execute(sys.argv[3]).get_as_arrow().num_rows
        gc.collect()
        began = time.monotonic()
        ladybug4j.shutdown()
        seconds = time.monotonic() - began
        try:
            ladybug4j.Database(sys.argv[2])
            later = None
        except ladybug4j.Ladybug4jError as error:
            later = error.code
        print(json.dumps({"refused": open_refused, "rows": rows, "seconds": seconds, "later": later}))
        """,
        str(tmp_path),
        str(BENCHMARK_DB),
        SMOKE_QUERY,
    )
    report = _child.report(outcome)
    assert report["refused"][0] == "LBJ-python-shutdown-refused"
    assert "1 databases are open" in report["refused"][1]
    assert report["rows"] == 11
    assert report["seconds"] < 30
    assert report["later"] == "LBJ-python-jvm-shut-down"


def test_ctrl_c_on_an_idle_jvm_is_a_python_keyboard_interrupt(tmp_path):
    child = _child.start(
        """
        import json, sys, time
        import ladybug4j
        ladybug4j.start(log_directory=sys.argv[1])
        interrupted = False
        print("READY", flush=True)
        try:
            time.sleep(30)
        except KeyboardInterrupt:
            interrupted = True
        with ladybug4j.Database(sys.argv[2]) as db:
            rows = ladybug4j.Connection(db).execute(sys.argv[3]).get_as_arrow().num_rows
        print(json.dumps({"interrupted": interrupted, "rows": rows}))
        """,
        str(tmp_path),
        str(BENCHMARK_DB),
        SMOKE_QUERY,
    )
    child.wait_for_line("READY")
    child.interrupt()
    assert _child.report(child.finish()) == {"interrupted": True, "rows": 11}
