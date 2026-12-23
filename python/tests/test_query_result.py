"""QueryResult: the upstream-shaped API, forward-only reads, and zero-copy import."""

from __future__ import annotations

import builtins
import gc
import inspect

import pyarrow as pa
import pytest

import ladybug4j
from conftest import BENCHMARK_DB, BULK_DB, REPOSITORY, SMOKE_QUERY, SMOKE_ROWS, client_results
from ladybug4j import connection as connection_module

BULK_QUERY = "MATCH (b:bulk) RETURN b.id"
BULK_ROWS = 131_080
PERSON_QUERY = "MATCH (p:Person) RETURN p.ID, p.lastName"


class RecordingReader:
    """Stands in for the imported reader and records the buffer addresses of every batch."""

    def __init__(self, reader: pa.RecordBatchReader) -> None:
        self.reader = reader
        self.schema = reader.schema
        self.batches: list[list[int]] = []
        self.rows: list[int] = []
        self.values: list = []

    def read_next_batch(self) -> pa.RecordBatch:
        batch = self.reader.read_next_batch()
        self.batches.append(buffer_addresses(batch))
        self.rows.append(batch.num_rows)
        self.values.extend(batch.column(0).to_pylist())
        return batch

    def close(self) -> None:
        self.reader.close()


def buffer_addresses(batch) -> list[int]:
    return [buffer.address for column in batch.columns for buffer in column.buffers() if buffer is not None]


INT_WIDTHS_DB = REPOSITORY / "fixtures/native-v49/node-scan/int-widths-db/int-widths-db"


@pytest.fixture
def recorded(monkeypatch):
    readers: list[RecordingReader] = []
    real_export = connection_module._export

    def recording_export(session, handle):
        readers.append(RecordingReader(real_export(session, handle)))
        return readers[-1]

    monkeypatch.setattr(connection_module, "_export", recording_export)
    return readers


@pytest.fixture
def benchmark(jvm):
    with ladybug4j.Database(BENCHMARK_DB) as database:
        yield database


@pytest.fixture
def bulk(jvm):
    with ladybug4j.Database(BULK_DB) as database:
        yield database


@pytest.mark.parametrize(
    ("method", "signature"),
    [
        (
            ladybug4j.Database.__init__,
            "(self, path, *, threads=None, codegen=None, optimizer_rules=None,"
            " disabled_optimizer_rules=None, spill_dir=None, max_spill=None)",
        ),
        (ladybug4j.Database.memory_status, "(self)"),
        (ladybug4j.Database.catalog, "(self)"),
        (ladybug4j.Database.completions, "(self, text, cursor)"),
        (ladybug4j.Connection.execute, "(self, query, parameters=None, *, profile=False)"),
        (ladybug4j.Connection.explain, "(self, query, codegen=False)"),
        (ladybug4j.Connection.interrupt, "(self)"),
        (ladybug4j.QueryResult.get_column_names, "(self)"),
        (ladybug4j.QueryResult.get_as_arrow, "(self, chunk_size=None)"),
        (ladybug4j.QueryResult.get_as_df, "(self)"),
        (ladybug4j.QueryResult.get_as_pl, "(self)"),
        (ladybug4j.QueryResult.read_next_batch, "(self)"),
        (ladybug4j.QueryResult.get_profile, "(self)"),
        (ladybug4j.QueryResult.close, "(self)"),
    ],
    ids=lambda value: getattr(value, "__qualname__", None),
)
def test_the_upstream_shaped_methods(method, signature):
    parameters = inspect.signature(method).parameters.values()
    assert str(inspect.Signature([parameter.replace(annotation=inspect.Parameter.empty) for parameter in parameters])) == signature


def test_query_to_arrow_has_the_column_names_types_and_rows(benchmark):
    result = ladybug4j.Connection(benchmark).execute(SMOKE_QUERY)
    assert result.get_column_names() == ["p.ID", "p.lastName"]
    table = result.get_as_arrow()
    assert table.schema.types == [pa.int64(), pa.large_utf8()]
    assert [tuple(row.values()) for row in table.to_pylist()] == SMOKE_ROWS


def test_an_int128_literal_imports_as_decimal128(benchmark):
    result = ladybug4j.Connection(benchmark).execute("RETURN 170141183460469231731687303715884105727 AS big")
    table = result.get_as_arrow()
    assert table.schema.names == ["big"]
    assert table.schema.types == [pa.decimal128(38, 0)]
    assert [int(value) for value in table.column("big").to_pylist()] == [2**127 - 1]


def test_unsigned_extremes_round_trip(benchmark):
    result = ladybug4j.Connection(benchmark).execute(
        "RETURN CAST(255 AS UINT8) AS u8, to_uint64(18446744073709551615) AS u64, CAST(-128 AS INT8) AS i8"
    )
    table = result.get_as_arrow()
    assert table.schema.types == [pa.uint8(), pa.uint64(), pa.int8()]
    assert table.to_pylist() == [{"u8": 255, "u64": 2**64 - 1, "i8": -128}]


def test_a_serial_column_imports_as_int64_without_a_copy(jvm, recorded):
    with ladybug4j.Database(INT_WIDTHS_DB) as database:
        table = ladybug4j.Connection(database).execute(
            "MATCH (n:I) RETURN n.id ORDER BY n.id LIMIT 3"
        ).get_as_arrow()
    [reader] = recorded
    assert table.schema.types == [pa.int64()]
    assert table.column("n.id").to_pylist() == [0, 1, 2]
    assert [buffer_addresses(chunk) for chunk in table.to_batches()] == reader.batches


def test_count_and_sum_import_as_int64_and_decimal128(benchmark):
    result = ladybug4j.Connection(benchmark).execute(
        "MATCH (p:Person) RETURN COUNT(*) AS persons, SUM(p.ID) AS ids"
    )
    table = result.get_as_arrow()
    assert table.schema.names == ["persons", "ids"]
    assert table.schema.types == [pa.int64(), pa.decimal128(38, 0)]
    assert table.to_pylist() == [{"persons": 250, "ids": 250031125}]


def test_an_int64_and_string_table_has_the_stream_buffers(benchmark, recorded):
    table = ladybug4j.Connection(benchmark).execute(PERSON_QUERY).get_as_arrow()
    [reader] = recorded
    assert table.num_rows == 250
    assert [buffer_addresses(chunk) for chunk in table.to_batches()] == reader.batches


def test_chunk_size_slices_batches_without_merging_them(bulk, recorded):
    table = ladybug4j.Connection(bulk).execute(BULK_QUERY).get_as_arrow(1000)
    [reader] = recorded
    # Batch sizes follow the engine's morsels; the test needs several batches over 1,000 rows.
    assert len(reader.rows) > 1 and max(reader.rows) > 1000
    expected = [min(1000, rows - offset) for rows in reader.rows for offset in range(0, rows, 1000)]
    assert [chunk.num_rows for chunk in table.to_batches()] == expected
    assert table.column(0).to_pylist() == reader.values
    assert sorted(reader.values) == list(range(BULK_ROWS))


def test_unchunked_bulk_read_has_one_chunk_per_batch(bulk, recorded):
    table = ladybug4j.Connection(bulk).execute(BULK_QUERY).get_as_arrow()
    [reader] = recorded
    assert [chunk.num_rows for chunk in table.to_batches()] == reader.rows
    assert [buffer_addresses(chunk) for chunk in table.to_batches()] == reader.batches


@pytest.mark.parametrize("chunk_size", [0, -1])
def test_chunk_size_zero_or_minus_one_combines(bulk, chunk_size):
    table = ladybug4j.Connection(bulk).execute(BULK_QUERY).get_as_arrow(chunk_size)
    assert table.column(0).num_chunks == 1 and table.num_rows == BULK_ROWS


@pytest.mark.parametrize("chunk_size", [-2, 1.5, True, "10"])
def test_an_invalid_chunk_size_is_rejected(benchmark, chunk_size):
    result = ladybug4j.Connection(benchmark).execute(SMOKE_QUERY)
    with pytest.raises(ladybug4j.Ladybug4jError) as raised:
        result.get_as_arrow(chunk_size)
    assert raised.value.code == "LBJ-python-invalid-argument"
    assert result.get_as_arrow().num_rows == 11


def test_context_managers_close_in_order_and_the_table_outlives_them(jvm):
    with ladybug4j.Database(BULK_DB) as database:
        _, before = client_results(database)
        with ladybug4j.Connection(database) as connection, connection.execute(BULK_QUERY) as result:
            table = result.get_as_arrow()
            unread = connection.execute(BULK_QUERY)
        assert client_results(database)[1] != before, "the table still holds its result bytes"
        snapshot = table.column(0).to_pylist()
    assert table.column(0).to_pylist() == snapshot
    assert sorted(snapshot) == list(range(BULK_ROWS))
    del unread
    with ladybug4j.Database(BULK_DB) as database:
        assert client_results(database)[1] == []


def test_a_table_releases_its_bytes_only_when_released(bulk):
    baseline = client_results(bulk)
    table = ladybug4j.Connection(bulk).execute(BULK_QUERY).get_as_arrow()
    held = client_results(bulk)
    assert held[0] > baseline[0]
    del table
    gc.collect()
    assert client_results(bulk) == baseline


def test_closing_an_unread_result_cancels_it_and_frees_its_bytes(bulk):
    baseline = client_results(bulk)
    result = ladybug4j.Connection(bulk).execute(BULK_QUERY)
    result.close()
    result.close()
    gc.collect()
    assert client_results(bulk) == baseline


def test_a_second_read_fails_and_the_first_table_is_unaffected(benchmark):
    result = ladybug4j.Connection(benchmark).execute(SMOKE_QUERY)
    table = result.get_as_arrow()
    with pytest.raises(ladybug4j.Ladybug4jError) as raised:
        result.get_as_arrow()
    assert raised.value.code == "LBJ-python-result-consumed"
    for read in (result.get_as_df, result.get_as_pl):
        with pytest.raises(ladybug4j.Ladybug4jError):
            read()
    assert table.num_rows == 11


@pytest.mark.parametrize("keep_connection", [True, False], ids=["held-connection", "dropped-connection"])
def test_reading_after_the_database_closed_is_cancelled(jvm, keep_connection):
    database = ladybug4j.Database(BULK_DB)
    connection = ladybug4j.Connection(database)
    result = connection.execute(BULK_QUERY)
    if not keep_connection:
        # The result keeps its connection reachable from the database.
        del connection
        gc.collect()
    database.close()
    with pytest.raises(ladybug4j.QueryCancelledError) as raised:
        result.get_as_arrow()
    assert raised.value.code == "LBJ-processor-execution-cancelled"


@pytest.mark.parametrize("read", ["get_as_arrow", "get_as_df", "get_as_pl"])
def test_reading_a_closed_result_is_cancelled(bulk, read):
    result = ladybug4j.Connection(bulk).execute(BULK_QUERY)
    result.close()
    with pytest.raises(ladybug4j.QueryCancelledError) as raised:
        getattr(result, read)()
    assert raised.value.code == "LBJ-processor-execution-cancelled"


def test_reading_a_result_of_a_closed_connection_is_cancelled(bulk):
    connection = ladybug4j.Connection(bulk)
    result = connection.execute(BULK_QUERY)
    connection.close()
    with pytest.raises(ladybug4j.QueryCancelledError) as raised:
        result.get_as_arrow()
    assert raised.value.code == "LBJ-processor-execution-cancelled"


def test_pandas_and_polars_results(benchmark):
    connection = ladybug4j.Connection(benchmark)
    frame = connection.execute(SMOKE_QUERY).get_as_df()
    assert list(frame.columns) == ["p.ID", "p.lastName"] and len(frame) == 11
    polars_frame = connection.execute(SMOKE_QUERY).get_as_pl()
    assert polars_frame.columns == ["p.ID", "p.lastName"] and polars_frame.height == 11


@pytest.mark.parametrize(
    "expression",
    ["interval('1 day')", "[interval('1 day')]", "{a: interval('1 day')}", "map(['k'], [interval('1 day')])"],
)
def test_polars_refuses_intervals_and_leaves_the_result_unread(benchmark, expression):
    pytest.importorskip("polars")
    result = ladybug4j.Connection(benchmark).execute(f"RETURN {expression} AS v")
    with pytest.raises(ladybug4j.UnsupportedFeatureError) as raised:
        result.get_as_pl()
    assert raised.value.code == "LBJ-python-polars-interval" and "column v" in str(raised.value)
    assert result.get_as_arrow().num_rows == 1


@pytest.mark.parametrize(("package", "method"), [("pandas", "get_as_df"), ("polars", "get_as_pl")])
def test_a_missing_optional_dependency_names_its_extra(benchmark, monkeypatch, package, method):
    real_import = builtins.__import__

    def blocking_import(name, *args, **kwargs):
        if name == package or name.startswith(package + "."):
            raise ImportError(f"No module named {name!r}")
        return real_import(name, *args, **kwargs)

    monkeypatch.setattr(builtins, "__import__", blocking_import)
    result = ladybug4j.Connection(benchmark).execute(SMOKE_QUERY)
    with pytest.raises(ladybug4j.Ladybug4jError) as raised:
        getattr(result, method)()
    assert raised.value.code == "LBJ-python-optional-dependency"
    assert package in raised.value.message and f"ladybug4j[{package}]" in raised.value.message
    monkeypatch.undo()
    assert result.get_as_arrow().num_rows == 11


def read_to_end(result: ladybug4j.QueryResult) -> list[pa.RecordBatch]:
    batches = []
    while (batch := result.read_next_batch()) is not None:
        batches.append(batch)
    return batches


def test_batches_in_order_equal_the_whole_read_and_are_the_stream_buffers(jvm, recorded):
    # One worker makes the row order of two runs equal.
    with ladybug4j.Database(BULK_DB, threads=1) as database:
        connection = ladybug4j.Connection(database)
        result = connection.execute(BULK_QUERY)
        batches = read_to_end(result)
        reader = recorded[0]
        assert len(batches) > 1
        assert [buffer_addresses(batch) for batch in batches] == reader.batches
        assert result._state.closed
        whole = connection.execute(BULK_QUERY).get_as_arrow()
    assert pa.Table.from_batches(batches).column(0).to_pylist() == whole.column(0).to_pylist()


def test_the_end_is_sticky(benchmark):
    result = ladybug4j.Connection(benchmark).execute(SMOKE_QUERY)
    assert sum(batch.num_rows for batch in read_to_end(result)) == 11
    assert result.read_next_batch() is None
    assert result.read_next_batch() is None


def test_a_batch_read_after_close_is_cancelled(bulk):
    result = ladybug4j.Connection(bulk).execute(BULK_QUERY)
    assert result.read_next_batch().num_rows > 0
    result.close()
    with pytest.raises(ladybug4j.QueryCancelledError) as raised:
        result.read_next_batch()
    assert raised.value.code == "LBJ-processor-execution-cancelled"


def test_a_whole_read_after_a_batch_read_is_consumed(bulk):
    result = ladybug4j.Connection(bulk).execute(BULK_QUERY)
    batch = result.read_next_batch()
    values = batch.column(0).to_pylist()
    with pytest.raises(ladybug4j.Ladybug4jError) as raised:
        result.get_as_arrow()
    assert raised.value.code == "LBJ-python-result-consumed"
    assert batch.column(0).to_pylist() == values
    assert result.read_next_batch() is not None
    result.close()


def test_a_batch_read_after_a_whole_read_is_consumed(benchmark):
    result = ladybug4j.Connection(benchmark).execute(SMOKE_QUERY)
    table = result.get_as_arrow()
    with pytest.raises(ladybug4j.Ladybug4jError) as raised:
        result.read_next_batch()
    assert raised.value.code == "LBJ-python-result-consumed"
    assert table.num_rows == 11


def test_batches_outlive_the_database(jvm):
    database = ladybug4j.Database(BULK_DB)
    result = ladybug4j.Connection(database).execute(BULK_QUERY)
    first = result.read_next_batch()
    snapshot = first.column(0).to_pylist()
    database.close()
    gc.collect()
    assert first.column(0).to_pylist() == snapshot
    with pytest.raises(ladybug4j.QueryCancelledError):
        result.read_next_batch()
