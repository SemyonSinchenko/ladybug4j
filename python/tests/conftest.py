"""Shared fixtures; the guard plugin keeps the suite free of foreign processes and liblbug."""

from __future__ import annotations

from pathlib import Path

import _test_classes
import pytest

pytest_plugins = ["_guard"]

# The Java test-support classes, such as the nested stream producer, join every test JVM.
_test_classes.install()

# Release stress, interrupts, shutdown, and interpreter exit with live arrays: child processes and
# repeated loops. They run in the slow gate (`-m slow`), the rest in `check` (`-m "not slow"`).
SLOW_MODULES = {"test_bridge_stress", "test_interrupt", "test_connection_interrupt", "test_shutdown"}
SLOW_TEST_PREFIX = "test_interpreter_exit"


def pytest_configure(config: pytest.Config) -> None:
    config.addinivalue_line("markers", "slow: runs in the slow gate, not in check")


def pytest_collection_modifyitems(items: list[pytest.Item]) -> None:
    for item in items:
        if item.module.__name__ in SLOW_MODULES or item.name.startswith(SLOW_TEST_PREFIX):
            item.add_marker(pytest.mark.slow)

REPOSITORY = Path(__file__).resolve().parents[2]
# The jar smoke run's database: Person, Organisation, Place, Tag, and their edges.
BENCHMARK_DB = REPOSITORY / "fixtures/native-v49/optimizer/benchmark-small-db"
# The CSR fixture whose bulk node table has 131,080 rows, streamed in 2,048-row batches.
BULK_DB = REPOSITORY / "fixtures/native-v49/csr-scan/csr-scan-db/csr-scan-db"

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
    """CLIENT_RESULTS current bytes and holder names of ``database``, from its memory-status table."""
    rows = database.memory_status().to_pylist()
    current = [
        row["value"]
        for row in rows
        if row["section"] == "POOL" and row["name"] == "CLIENT_RESULTS" and row["metric"] == "current_bytes"
    ]
    holders = [row["name"] for row in rows if row["section"] == "HOLDER" and row["pool"] == "CLIENT_RESULTS"]
    assert len(current) == 1, rows
    return current[0], sorted(set(holders))


def memory_budget(database) -> int:
    """The memory budget of ``database``, from its memory-status table."""
    rows = database.memory_status().to_pylist()
    [budget] = [
        row["value"]
        for row in rows
        if row["section"] == "BUDGET" and row["name"] == "budget" and row["metric"] == "budget_bytes"
    ]
    return budget


def profile(database, query: str) -> list[dict]:
    """Runs ``query`` on ``database`` to its end and returns the rows of its profile table."""
    import ladybug4j

    with ladybug4j.Connection(database) as connection:
        result = connection.execute(query, profile=True)
        result.get_as_arrow()
        return result.get_profile().to_pylist()
