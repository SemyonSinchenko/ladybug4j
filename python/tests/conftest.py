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

    ladybug4j.start(log_directory=tmp_path_factory.mktemp("lb4j-logs"), log_level="INFO")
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
