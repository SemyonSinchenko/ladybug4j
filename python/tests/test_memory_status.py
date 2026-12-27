"""Database.memory_status: the budget, pool, and holder rows of the memory-status table."""

from __future__ import annotations

import gc

import pyarrow as pa
import pytest

import ladybug4j
from conftest import BULK_DB, SESSION_MAX_MEMORY
from ladybug4j import _memory

BULK_QUERY = "MATCH (b:bulk) RETURN b.id"


def result_holders(table: pa.Table) -> list[str]:
    return [row["name"] for row in table.to_pylist() if row["section"] == "HOLDER" and row["pool"] == "CLIENT_RESULTS"]


def test_the_table_has_the_budget_and_the_client_results_pool(jvm):
    with ladybug4j.Database(BULK_DB) as database:
        table = database.memory_status()
    assert table.column_names == ["section", "name", "pool", "metric", "value"]
    rows = table.to_pylist()
    budget = [(row["name"], row["value"]) for row in rows if row["section"] == "BUDGET" and row["metric"] == "budget_bytes"]
    data_budget = _memory.split(SESSION_MAX_MEMORY).data_budget
    assert budget == [("budget", data_budget), ("shared", data_budget)]
    pool = [
        row
        for row in rows
        if row["section"] == "POOL" and row["name"] == "CLIENT_RESULTS" and row["metric"] == "current_bytes"
    ]
    assert len(pool) == 1


def test_an_unread_result_is_a_holder_until_it_is_closed(jvm):
    with ladybug4j.Database(BULK_DB) as database:
        assert result_holders(database.memory_status()) == []
        result = ladybug4j.Connection(database).execute(BULK_QUERY)
        assert result_holders(database.memory_status()) != []
        result.close()
        gc.collect()
        assert result_holders(database.memory_status()) == []


def test_the_table_outlives_the_database(jvm):
    database = ladybug4j.Database(BULK_DB)
    table = database.memory_status()
    snapshot = table.to_pylist()
    database.close()
    gc.collect()
    assert table.to_pylist() == snapshot and snapshot


def test_a_closed_database_raises(jvm):
    database = ladybug4j.Database(BULK_DB)
    database.close()
    with pytest.raises(ladybug4j.Ladybug4jError) as raised:
        database.memory_status()
    assert raised.value.code == "LBJ-python-database-closed"


def shared_rows(database) -> dict[str, int]:
    rows = database.memory_status().to_pylist()
    return {row["metric"]: row["value"] for row in rows if row["section"] == "BUDGET" and row["name"] == "shared"}


def test_the_databases_of_the_process_share_its_data_budget(jvm):
    data_budget = _memory.split(SESSION_MAX_MEMORY).data_budget
    with ladybug4j.Database(BULK_DB) as first:
        alone = shared_rows(first)["database_count"]
        with ladybug4j.Database(BULK_DB) as second:
            result = ladybug4j.Connection(second).execute(BULK_QUERY)
            rows = shared_rows(first)
            assert rows["budget_bytes"] == data_budget
            assert rows["database_count"] == alone + 1
            assert 0 < rows["total_bytes"] <= data_budget
            result.close()
        assert shared_rows(first)["database_count"] == alone
