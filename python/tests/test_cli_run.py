"""The console command in child processes, on the committed fixture databases.

Each run starts its own JVM, so every case is a ``python -m ladybug4j`` child process.
"""

from __future__ import annotations

import json
import os
import sys
import time
from pathlib import Path

import _child
import pyarrow.ipc as pa_ipc
import pytest

import ladybug4j
from conftest import BENCHMARK_DB, BULK_DB, SMOKE_QUERY, SMOKE_ROWS

TESTS = str(Path(__file__).parent)
# A string with a comma and a quote, a null, an INT64, and a DATE.
TYPES_QUERY = "MATCH (p:Person) WHERE p.ID = 1000042 RETURN p.ID, 'a,\"b' AS s, NULL AS n, p.birthday"
EMPTY_QUERY = "MATCH (p:Person) WHERE p.ID = -1 RETURN p.ID, p.lastName"
SMOKE_TABLE = "p.ID    | p.lastName\n--------+-----------\n" + "".join(
    f"{identifier} | {name}\n" for identifier, name in SMOKE_ROWS
)
SMOKE_CSV = '"p.ID","p.lastName"\n' + "".join(f'{identifier},"{name}"\n' for identifier, name in SMOKE_ROWS)


def ladybug4j_command(tmp_path: Path, *args: str, **options) -> _child.CommandOutcome:
    return _child.run_command(str(BENCHMARK_DB), "--log-dir", str(tmp_path / "logs"), *args, **options)


def succeeded(outcome: _child.CommandOutcome) -> bytes:
    assert outcome.returncode == 0 and outcome.stderr == "", outcome
    return outcome.stdout


def test_a_query_prints_a_table(tmp_path):
    assert succeeded(ladybug4j_command(tmp_path, "-c", SMOKE_QUERY)).decode("utf-8") == SMOKE_TABLE


def test_csv_quotes_and_nulls(tmp_path):
    out = succeeded(ladybug4j_command(tmp_path, "-c", TYPES_QUERY, "--output", "csv"))
    assert out.decode("utf-8") == '"p.ID","s","n","p.birthday"\n1000042,"a,""b",,1984-08-13\n'


def test_json_types(tmp_path):
    out = succeeded(ladybug4j_command(tmp_path, "-c", TYPES_QUERY, "--output", "json"))
    assert [json.loads(line) for line in out.decode("utf-8").splitlines()] == [
        {"p.ID": 1000042, "s": 'a,"b', "n": None, "p.birthday": "1984-08-13"}
    ]


def test_arrow_output_equals_get_as_arrow(jvm, tmp_path):
    out = succeeded(ladybug4j_command(tmp_path, "-c", SMOKE_QUERY, "--output", "arrow"))
    streamed = pa_ipc.open_stream(out).read_all()
    with ladybug4j.Database(BENCHMARK_DB) as database:
        direct = ladybug4j.Connection(database).execute(SMOKE_QUERY).get_as_arrow()
    assert streamed.schema == direct.schema
    assert streamed.equals(direct)


@pytest.mark.parametrize(
    ("output", "expected"),
    [("table", b"p.ID | p.lastName\n-----+-----------\n"), ("csv", b'"p.ID","p.lastName"\n'), ("json", b"")],
)
def test_an_empty_result(tmp_path, output, expected):
    assert succeeded(ladybug4j_command(tmp_path, "-c", EMPTY_QUERY, "--output", output)) == expected


def test_an_empty_arrow_result(tmp_path):
    reader = pa_ipc.open_stream(succeeded(ladybug4j_command(tmp_path, "-c", EMPTY_QUERY, "--output", "arrow")))
    assert reader.schema.names == ["p.ID", "p.lastName"]
    assert list(reader) == []


def test_a_query_file_and_standard_input(tmp_path):
    query = tmp_path / "query.cypher"
    query.write_text(SMOKE_QUERY.replace(" WHERE", "\nWHERE").replace(" RETURN", "\nRETURN") + "\n", encoding="utf-8")
    assert succeeded(ladybug4j_command(tmp_path, "-f", str(query), "--output", "csv")).decode() == SMOKE_CSV
    from_stdin = ladybug4j_command(tmp_path, "-f", "-", "--output", "csv", input=query.read_bytes())
    assert succeeded(from_stdin).decode() == SMOKE_CSV


def single_error_line(outcome: _child.CommandOutcome, status: int) -> str:
    assert outcome.returncode == status and outcome.stdout == b"", outcome
    lines = outcome.stderr.splitlines()
    assert len(lines) == 1, outcome
    return lines[0]


def test_a_syntax_error(tmp_path):
    line = single_error_line(ladybug4j_command(tmp_path, "-c", "MATCH (p:Person RETURN p"), 1)
    assert line.startswith("LBJ-client-parser: ")


def test_an_unsupported_feature(tmp_path):
    write = "MATCH (a) SET a.x = 1 RETURN a"
    line = single_error_line(ladybug4j_command(tmp_path, "-c", write), 1)
    assert line.startswith("LBJ-parser-unsupported-clauses: ")


def test_a_database_that_cannot_be_opened(tmp_path):
    outcome = _child.run_command(str(tmp_path / "missing"), "--log-dir", str(tmp_path / "logs"), "-c", SMOKE_QUERY)
    assert single_error_line(outcome, 1).startswith("LBJ-client-open: ")


def test_a_missing_query_file(tmp_path):
    line = single_error_line(ladybug4j_command(tmp_path, "-f", str(tmp_path / "missing.cypher")), 1)
    assert line.startswith("LBJ-python-invalid-argument: -f ")


def test_an_option_error_starts_no_jvm(tmp_path):
    line = single_error_line(ladybug4j_command(tmp_path, "-c", SMOKE_QUERY, "--threads", "0"), 2)
    assert line.startswith("LBJ-python-invalid-argument: --threads")
    assert not (tmp_path / "logs").exists()


def test_work_dir_options_reach_the_database_and_leave_no_spill_file(tmp_path):
    work = tmp_path / "work" / "created"
    spill = work / "spill"
    out = succeeded(ladybug4j_command(tmp_path, "-c", SMOKE_QUERY, "--work-dir", str(work), "--max-spill", "1G"))
    assert out.decode("utf-8") == SMOKE_TABLE
    # The engine created the spill directory when the database opened and removed its files at close.
    assert spill.is_dir() and list(spill.iterdir()) == []
    [log] = (tmp_path / "logs").glob("*/python.log")
    assert "no effect" not in log.read_text(encoding="utf-8")


def test_a_closed_standard_output_exits_141(tmp_path):
    outcome = _child.run_command(
        str(BULK_DB), "--log-dir", str(tmp_path / "logs"), "-c", "MATCH (b:bulk) RETURN b.id", close_stdout=True
    )
    assert outcome.returncode == 141 and outcome.stderr == "", outcome


INTERRUPTED_CLI = """
    import sys
    sys.path.insert(0, sys.argv[1])
    from _blocking import BlockedDatabase
    from ladybug4j import cli

    def blocked_database(path, **options):
        # The CLI's database with a full budget, so the query waits in Java until cancelled.
        blocked = BlockedDatabase(path, memory_wait_seconds=5)
        blocked.fill()
        print("READY", flush=True)
        return blocked.database

    cli.Database = blocked_database
    sys.exit(cli.main(sys.argv[2:]))
    """


def test_sigint_cancels_the_query_and_exits_130(tmp_path):
    child = _child.start(
        INTERRUPTED_CLI, TESTS, str(BULK_DB), "--log-dir", str(tmp_path), "-c", "MATCH (b:bulk) RETURN b.id"
    )
    child.wait_for_line("READY")
    time.sleep(0.5)
    child.interrupt()
    outcome = child.finish()
    assert outcome.returncode == 130, outcome
    assert outcome.stdout == "READY\n" and outcome.stderr == "", outcome


def repl(tmp_path: Path, text: str, *options: str) -> _child.CommandOutcome:
    return ladybug4j_command(tmp_path, "--output", "csv", *options, input=text.encode("utf-8"))


def test_the_repl_runs_queries_until_quit(tmp_path):
    script = (
        "MATCH (p:Person)\n"
        "WHERE p.firstName = 'First001'\n"
        "RETURN p.ID, p.lastName;\n"
        "\n"
        "MATCH (p:Person) WHERE p.ID = 1000042 RETURN p.ID;\n"
        ":quit\n"
        "MATCH (p:Person) WHERE p.ID = 1000043 RETURN p.ID;\n"
    )
    out = succeeded(repl(tmp_path, script)).decode("utf-8")
    assert out == SMOKE_CSV + '"p.ID"\n1000042\n'


def test_an_error_does_not_end_the_repl(tmp_path):
    outcome = repl(tmp_path, "MATCH (p:Person RETURN p;\nMATCH (p:Person) WHERE p.ID = 1000042 RETURN p.ID;\n")
    assert outcome.returncode == 0, outcome
    assert outcome.stdout.decode("utf-8") == '"p.ID"\n1000042\n'
    [line] = outcome.stderr.splitlines()
    assert line.startswith("LBJ-client-parser: ")


def test_the_repl_rejects_arrow_output(tmp_path):
    outcome = ladybug4j_command(tmp_path, "--output", "arrow", input=b"RETURN 1;\n")
    line = single_error_line(outcome, 2)
    assert line.startswith("LBJ-python-invalid-argument: --output arrow needs -c or -f")
    assert not (tmp_path / "logs").exists()


def test_the_console_scripts_run_cli_main_and_tui_main():
    import tomllib

    pyproject = tomllib.loads((Path(TESTS).parent / "pyproject.toml").read_text(encoding="utf-8"))
    assert pyproject["project"]["scripts"] == {
        "ladybug4j": "ladybug4j.cli:main",
        "ladybug4j-tui": "ladybug4j.cli:tui_main",
    }


def test_tui_on_a_database_that_cannot_be_opened(tmp_path):
    outcome = _child.run_command(str(tmp_path / "missing"), "--log-dir", str(tmp_path / "logs"), "--tui")
    assert single_error_line(outcome, 1).startswith("LBJ-client-open: ")


def test_tui_starts_on_a_terminal_and_quits(tmp_path):
    outcome = _child.run_in_terminal(
        [sys.executable, "-m", "ladybug4j", str(BENCHMARK_DB), "--tui", "--log-dir", str(tmp_path / "logs")],
        # The status bar shows the memory summary once the interface is up; Ctrl+Q quits.
        [("memory ", b"\x11")],
        env={**os.environ, "XDG_STATE_HOME": str(tmp_path / "state")},
    )
    assert outcome.returncode == 0, outcome.screen[-2000:]
    # The help line starts with the run key and ends with the key map key.
    assert "Run" in outcome.screen and "Keybindings" in outcome.screen and "idle" in outcome.screen


def test_max_rows_reaches_the_tui(tmp_path):
    outcome = _child.run_in_terminal(
        [sys.executable, "-m", "ladybug4j", str(BENCHMARK_DB), "--tui", "--max-rows", "5", "--log-dir", str(tmp_path / "logs")],
        # Types a 250-row query, runs it with Ctrl+R, and quits with Ctrl+Q once it is cut.
        [("memory ", b"MATCH (p:Person) RETURN p.ID\x12"), ("first 5 rows", b"\x11")],
        env={**os.environ, "XDG_STATE_HOME": str(tmp_path / "state")},
    )
    assert outcome.returncode == 0, outcome.screen[-2000:]
