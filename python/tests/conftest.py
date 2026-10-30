"""Shared fixtures; the guard plugin keeps the suite free of foreign processes and liblbug."""

from __future__ import annotations

from pathlib import Path

import pytest

pytest_plugins = ["_guard"]

REPOSITORY = Path(__file__).resolve().parents[2]
# The jar smoke run's database: Person, Organisation, Place, Tag, and their edges.
BENCHMARK_DB = REPOSITORY / "fixtures/native-v47/optimizer/benchmark-small-db"
# The CSR fixture whose bulk node table has 131,080 rows, streamed in 2,048-row batches.
BULK_DB = REPOSITORY / "fixtures/native-v47/csr-scan/csr-scan-db/csr-scan-db"

# The test process's memory limit: a 512 MiB heap and a data budget of 1,408 MiB.
SESSION_MAX_MEMORY = 2 << 30

SMOKE_QUERY = "MATCH (p:Person) WHERE p.firstName = 'First001' RETURN p.ID, p.lastName"
# Hand-checked in main/src/smoke/.../FatJarSmoke.java against the fixture generator.
SMOKE_ROWS = [
    (1000042, "Last237"),
    (1000043, "Last000"),
    (1000079, "Last030"),
    (1000104, "Last042"),
    (1000109, "Last000"),
    (1000120, "Last151"),
    (1000130, "Last250"),
    (1000160, "Last096"),
    (1000170, "Last006"),
    (1000182, "Last236"),
    (1000189, "Last352"),
]


@pytest.fixture(scope="session")
def jvm(tmp_path_factory: pytest.TempPathFactory) -> Path:
    """The JVM of the test process, started once; yields its per-process log directory."""
    import ladybug4j
    from ladybug4j import _jvm

    ladybug4j.start(log_directory=tmp_path_factory.mktemp("lb4j-logs"), log_level="INFO", max_memory=SESSION_MAX_MEMORY)
    return _jvm.log_directory()


def client_results(database) -> tuple[int, list[str]]:
    """CLIENT_RESULTS current bytes and holder names of ``database``, from its memory-status table.

    The table is exported into a stream struct the test allocates and imports itself.
    """
    import ctypes

    import pyarrow as pa

    from ladybug4j import _bridge
    from ladybug4j.connection import ArrowArrayStream

    stream = ArrowArrayStream()
    _bridge.memory_status(database._session, ctypes.addressof(stream))
    rows = pa.RecordBatchReader._import_from_c(ctypes.addressof(stream)).read_all().to_pylist()
    current = [
        row["value"]
        for row in rows
        if row["section"] == "POOL" and row["name"] == "CLIENT_RESULTS" and row["metric"] == "current_bytes"
    ]
    holders = [row["name"] for row in rows if row["section"] == "HOLDER" and row["pool"] == "CLIENT_RESULTS"]
    assert len(current) == 1, rows
    return current[0], sorted(set(holders))


def _import_table(fill) -> list[dict]:
    import ctypes

    import pyarrow as pa

    from ladybug4j.connection import ArrowArrayStream

    stream = ArrowArrayStream()
    fill(ctypes.addressof(stream))
    return pa.RecordBatchReader._import_from_c(ctypes.addressof(stream)).read_all().to_pylist()


def memory_budget(database) -> int:
    """The memory budget of ``database``, from its memory-status table."""
    from ladybug4j import _bridge

    rows = _import_table(lambda address: _bridge.memory_status(database._session, address))
    [budget] = [row["value"] for row in rows if row["section"] == "BUDGET" and row["metric"] == "budget_bytes"]
    return budget


def profile(database, query: str) -> list[dict]:
    """Runs ``query`` on ``database`` to its end and returns the rows of its profile table."""
    import time

    import ladybug4j
    from ladybug4j import _bridge

    session = database._session
    handle = _bridge.prepare(session, query)
    try:
        _bridge.run(session, handle)
        _import_table(lambda address: _bridge.export_stream(session, handle, address))
        # The profile is kept when production ends, which may follow the last batch slightly.
        deadline = time.monotonic() + 10
        while True:
            try:
                return _import_table(lambda address: _bridge.profile(session, handle, address))
            except ladybug4j.Ladybug4jError as error:
                if error.code != "LBJ-client-invalid-state" or time.monotonic() > deadline:
                    raise
                time.sleep(0.01)
    finally:
        _bridge.close_result(session, handle)
