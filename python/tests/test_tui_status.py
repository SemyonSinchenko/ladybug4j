"""The status bar's text: states, elapsed time, rows, and the memory summary."""

from __future__ import annotations

import pyarrow as pa
import pytest

from ladybug4j.tui.status import (
    CANCELLED,
    CANCELLING,
    CUT,
    DONE,
    FAILED,
    IDLE,
    RUNNING,
    Status,
    format_bytes,
    memory_summary,
    status_text,
)

MIB = 1 << 20


def memory_table(rows: list[tuple[str, str, str | None, str, int]]) -> pa.Table:
    columns = list(zip(*rows)) if rows else [[], [], [], [], []]
    return pa.table(
        {
            "section": pa.array(columns[0], pa.string()),
            "name": pa.array(columns[1], pa.string()),
            "pool": pa.array(columns[2], pa.string()),
            "metric": pa.array(columns[3], pa.string()),
            "value": pa.array(columns[4], pa.int64()),
        }
    )


def test_the_memory_summary_reads_the_budget_and_client_results_rows():
    table = memory_table(
        [
            ("BUDGET", "database", None, "budget_bytes", 1408 * MIB),
            ("BUDGET", "database", None, "total_bytes", 12 * MIB + MIB // 2),
            ("POOL", "PAGE_CACHE", None, "current_bytes", 9 * MIB),
            ("POOL", "CLIENT_RESULTS", None, "current_bytes", 3 * MIB),
            ("POOL", "CLIENT_RESULTS", None, "peak_bytes", 7 * MIB),
            ("HOLDER", "result-1", "CLIENT_RESULTS", "current_bytes", 3 * MIB),
        ]
    )
    assert memory_summary(table) == "memory 12.5 MiB / 1.4 GiB · results 3.0 MiB"


def test_a_table_without_the_rows_reads_as_unknown():
    assert memory_summary(memory_table([])) == "memory unknown"


@pytest.mark.parametrize(
    ("count", "text"), [(0, "0 B"), (1023, "1023 B"), (1024, "1.0 KiB"), (3 * MIB // 2, "1.5 MiB"), (5 << 40, "5.0 TiB")]
)
def test_bytes_use_binary_units(count, text):
    assert format_bytes(count) == text


MEMORY = "memory 1.0 MiB / 1.4 GiB · results 0 B"


@pytest.mark.parametrize(
    ("status", "text"),
    [
        (Status(IDLE, memory=MEMORY), f"idle · {MEMORY}"),
        (Status(IDLE, memory=MEMORY, note="nothing to run"), f"idle · nothing to run · {MEMORY}"),
        (Status(RUNNING, 1.234, 2048, memory=MEMORY), f"running · 1.23 s · 2,048 rows · {MEMORY}"),
        (Status(CANCELLING, 3.5, 0, memory=MEMORY), f"cancelling · 3.50 s · 0 rows · {MEMORY}"),
        (Status(DONE, 0.031, 11, memory=MEMORY), f"done · 0.03 s · 11 rows · {MEMORY}"),
        (Status(DONE, 0.5, 1), "done · 0.50 s · 1 row"),
        (Status(DONE, 12.25, 0), "done · 12.2 s · 0 rows"),
        (Status(CUT, 75, 10_000, 10_000, MEMORY), f"done · 1 min 15 s · first 10,000 rows (result cut at the row limit) · {MEMORY}"),
        (Status(CANCELLED, 2.0, 2048, memory=MEMORY), f"cancelled after 2.00 s · {MEMORY}"),
        (Status(FAILED, 0.004, memory=MEMORY), f"failed after 0.00 s · {MEMORY}"),
        (Status(RUNNING, 1.0, 0, note="a query is already running"), "running · 1.00 s · 0 rows · a query is already running"),
    ],
)
def test_each_state_reads_as_expected(status, text):
    assert status_text(status) == text
