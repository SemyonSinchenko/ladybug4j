"""execute(profile=True) and QueryResult.get_profile: the opt-in execution profile."""

from __future__ import annotations

import gc

import pytest

import ladybug4j
from conftest import BENCHMARK_DB, BULK_DB, SMOKE_QUERY, client_results

BULK_QUERY = "MATCH (b:bulk) RETURN b.id"


@pytest.fixture
def benchmark(jvm):
    with ladybug4j.Database(BENCHMARK_DB) as database:
        with ladybug4j.Connection(database) as connection:
            yield connection


@pytest.fixture
def bulk(jvm):
    with ladybug4j.Database(BULK_DB) as database:
        yield database


def unavailable(result) -> str:
    with pytest.raises(ladybug4j.Ladybug4jError) as raised:
        result.get_profile()
    assert type(raised.value) is ladybug4j.Ladybug4jError
    assert raised.value.code == "LBJ-python-profile-unavailable"
    return raised.value.message


def test_the_profile_after_a_whole_read(benchmark):
    result = benchmark.execute(SMOKE_QUERY, profile=True)
    result.get_as_arrow()
    table = result.get_profile()
    assert table.column_names == ["pipeline", "operator", "operator_name", "metric", "value"]
    rows = table.to_pylist()
    operators = {(row["pipeline"], row["operator"]) for row in rows if row["operator"] != -1}
    pipelines = {row["pipeline"] for row in rows}
    assert operators and pipelines
    for metric in ("time_nanos", "output_rows"):
        assert {(row["pipeline"], row["operator"]) for row in rows if row["metric"] == metric} == operators
    assert {row["pipeline"] for row in rows if row["metric"] == "wall_nanos" and row["operator"] == -1} == pipelines
    batched = {(row["pipeline"], row["operator"]) for row in rows if row["metric"] == "batches" and row["value"] > 0}
    timed = {(row["pipeline"], row["operator"]) for row in rows if row["metric"] == "time_nanos" and row["value"] > 0}
    assert batched and batched <= timed, "a profiled run times every operator that produced a batch"
    assert result.get_profile() is table


def test_the_profile_after_batch_reads(bulk):
    with ladybug4j.Connection(bulk) as connection:
        result = connection.execute(BULK_QUERY, profile=True)
        rows_read, batches = 0, 0
        while (batch := result.read_next_batch()) is not None:
            rows_read += batch.num_rows
            batches += 1
        assert batches > 1
        rows = result.get_profile().to_pylist()
    [collected] = [
        row["value"] for row in rows if row["operator_name"] == "RESULT_COLLECTOR" and row["metric"] == "output_rows"
    ]
    assert collected == rows_read == 131_080


def test_a_profile_not_requested_is_unavailable(benchmark):
    result = benchmark.execute(SMOKE_QUERY)
    result.get_as_arrow()
    assert "not requested" in unavailable(result)


def test_a_result_closed_before_its_end_has_no_profile(bulk):
    with ladybug4j.Connection(bulk) as connection:
        result = connection.execute(BULK_QUERY, profile=True)
        assert result.read_next_batch() is not None
        result.close()
        assert "not read to its end" in unavailable(result)


def test_the_profile_memory_is_released(bulk):
    gc.collect()
    before = client_results(bulk)[0]
    with ladybug4j.Connection(bulk) as connection:
        result = connection.execute(BULK_QUERY, profile=True)
        table = result.get_as_arrow()
        profile = result.get_profile()
        assert table.num_rows == 131_080 and profile.num_rows > 0
        del table, profile, result
    gc.collect()
    assert client_results(bulk) == (before, [])
