"""The status bar's text: states, elapsed time, rows, and the memory summary."""

from __future__ import annotations

import pytest

from ladybug4j.tui.status import (
    CANCELLED,
    CANCELLING,
    CUT,
    DONE,
    FAILED,
    IDLE,
    RUNNING,
    Shown,
    Status,
    format_bytes,
    memory_lines,
    memory_summary,
    status_text,
)

MIB = 1 << 20


def memory_rows(rows: list[tuple[str, str, str | None, str, int]]) -> list[dict]:
    return [dict(zip(("section", "name", "pool", "metric", "value"), row)) for row in rows]


def test_the_memory_summary_reads_the_budget_and_client_results_rows():
    rows = memory_rows(
        [
            ("BUDGET", "database", None, "budget_bytes", 1408 * MIB),
            ("BUDGET", "database", None, "total_bytes", 12 * MIB + MIB // 2),
            ("POOL", "PAGE_CACHE", None, "current_bytes", 9 * MIB),
            ("POOL", "CLIENT_RESULTS", None, "current_bytes", 3 * MIB),
            ("POOL", "CLIENT_RESULTS", None, "peak_bytes", 7 * MIB),
            ("HOLDER", "result-1", "CLIENT_RESULTS", "current_bytes", 3 * MIB),
        ]
    )
    assert memory_summary(rows) == "memory 12.5 MiB / 1.4 GiB · results 3.0 MiB"


def test_a_table_without_the_rows_reads_as_unknown():
    assert memory_summary([]) == "memory unknown"


def test_the_memory_tab_lists_the_budget_pools_and_result_holders():
    rows = memory_rows(
        [
            ("BUDGET", "budget", None, "budget_bytes", 1408 * MIB),
            ("BUDGET", "budget", None, "query_limit_bytes", 512 * MIB),
            ("BUDGET", "budget", None, "total_bytes", 12 * MIB),
            ("POOL", "PAGE_CACHE", "PAGE_CACHE", "share_bytes", 700 * MIB),
            ("POOL", "PAGE_CACHE", "PAGE_CACHE", "current_bytes", 9 * MIB),
            ("POOL", "PAGE_CACHE", "PAGE_CACHE", "high_water_bytes", 10 * MIB),
            ("POOL", "PAGE_CACHE", "PAGE_CACHE", "wait_count", 0),
            ("POOL", "CLIENT_RESULTS", "CLIENT_RESULTS", "share_bytes", 140 * MIB),
            ("POOL", "CLIENT_RESULTS", "CLIENT_RESULTS", "current_bytes", 3 * MIB),
            ("POOL", "CLIENT_RESULTS", "CLIENT_RESULTS", "high_water_bytes", 7 * MIB),
            ("POOL", "CLIENT_RESULTS", "CLIENT_RESULTS", "wait_count", 2),
            ("POOL", "CLIENT_RESULTS", "CLIENT_RESULTS", "denial_count", 1),
            ("HOLDER", "page cache", "PAGE_CACHE", "bytes", 9 * MIB),
            ("HOLDER", "result 1", "CLIENT_RESULTS", "bytes", 3 * MIB),
        ]
    )
    assert memory_lines(rows, Shown(2048, 1, 3 * MIB)) == [
        "budget 1.4 GiB · query limit 512.0 MiB · reserved 12.0 MiB",
        "",
        "pool            current  high water      share",
        "PAGE_CACHE      9.0 MiB    10.0 MiB  700.0 MiB",
        "CLIENT_RESULTS  3.0 MiB     7.0 MiB  140.0 MiB  2 waits, 1 denials",
        "",
        "shown result: 2,048 rows in 1 batch, 3.0 MiB",
        "CLIENT_RESULTS holders:",
        "  result 1  3.0 MiB",
    ]


def test_the_memory_tab_shows_the_memory_databases_share():
    rows = memory_rows(
        [
            ("BUDGET", "budget", None, "budget_bytes", 1408 * MIB),
            ("BUDGET", "budget", None, "total_bytes", 12 * MIB),
            ("BUDGET", "shared", None, "budget_bytes", 1408 * MIB),
            ("BUDGET", "shared", None, "total_bytes", 20 * MIB),
            ("BUDGET", "shared", None, "database_count", 2),
            ("POOL", "CLIENT_RESULTS", "CLIENT_RESULTS", "current_bytes", 0),
        ]
    )
    assert memory_lines(rows, Shown())[:3] == [
        "budget 1.4 GiB · query limit ? · reserved 12.0 MiB",
        "shared by 2 databases: 20.0 MiB / 1.4 GiB",
        "",
    ]
    assert memory_summary(rows) == "memory 12.0 MiB / 1.4 GiB · results 0 B"


def test_the_memory_tab_says_when_no_result_is_held():
    lines = memory_lines(memory_rows([("BUDGET", "budget", None, "budget_bytes", MIB)]), Shown())
    assert lines[0] == "budget 1.0 MiB · query limit ? · reserved ?"
    assert lines[-2:] == ["shown result: 0 rows in 0 batches, 0 B", "CLIENT_RESULTS holders: none"]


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
