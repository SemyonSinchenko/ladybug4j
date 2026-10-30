"""Connection.interrupt: cancels the connection's running queries without waiting or closing."""

from __future__ import annotations

import gc
import threading
import time

import pytest

import ladybug4j
from _blocking import BlockedDatabase
from conftest import BENCHMARK_DB, BULK_DB, SMOKE_QUERY, SMOKE_ROWS, client_results

BULK_QUERY = "MATCH (b:bulk) RETURN b.id"
BULK_ROWS = 131_080


@pytest.fixture
def bulk(jvm):
    with ladybug4j.Database(BULK_DB) as database:
        yield database


def test_interrupt_during_execute_from_another_thread(jvm):
    blocked = BlockedDatabase(BULK_DB, memory_wait_seconds=5)
    try:
        connection = ladybug4j.Connection(blocked.database)
        blocked.fill()
        outcome: list = []

        def execute():
            began = time.monotonic()
            try:
                connection.execute(BULK_QUERY)
                outcome.append(("returned", None))
            except ladybug4j.Ladybug4jError as error:
                outcome.append((type(error), error.code))
            outcome.append(time.monotonic() - began)

        thread = threading.Thread(target=execute)
        thread.start()
        deadline = time.monotonic() + 10
        while not connection._executing and time.monotonic() < deadline:
            time.sleep(0.01)
        time.sleep(0.3)
        began = time.monotonic()
        connection.interrupt()
        assert time.monotonic() - began < 1, "interrupt waited for the query"
        thread.join(30)
        assert not thread.is_alive()
        assert outcome[0] == (ladybug4j.QueryCancelledError, "LBJ-processor-execution-cancelled")
        assert outcome[1] < 30
        blocked.release()
        gc.collect()
        assert [holder for holder in client_results(blocked.database)[1] if holder != "test-hog"] == []
    finally:
        blocked.close()


def test_interrupt_a_partly_read_result(bulk):
    before = client_results(bulk)[0]
    connection = ladybug4j.Connection(bulk)
    result = connection.execute(BULK_QUERY)
    first = result.read_next_batch()
    values = first.column(0).to_pylist()
    connection.interrupt()
    with pytest.raises(ladybug4j.QueryCancelledError) as raised:
        result.read_next_batch()
    assert raised.value.code == "LBJ-processor-execution-cancelled"
    assert first.column(0).to_pylist() == values
    result.close()
    del first
    gc.collect()
    assert client_results(bulk)[0] == before


def test_interrupt_with_nothing_running_has_no_effect(jvm):
    with ladybug4j.Database(BENCHMARK_DB) as database:
        connection = ladybug4j.Connection(database)
        connection.interrupt()
        table = connection.execute(SMOKE_QUERY).get_as_arrow()
        assert [tuple(row.values()) for row in table.to_pylist()] == SMOKE_ROWS
        connection.interrupt()
        assert connection.execute(SMOKE_QUERY).get_as_arrow().num_rows == len(SMOKE_ROWS)


def test_interrupt_affects_only_its_own_connection(bulk):
    first, second = ladybug4j.Connection(bulk), ladybug4j.Connection(bulk)
    interrupted, untouched = first.execute(BULK_QUERY), second.execute(BULK_QUERY)
    first.interrupt()
    with pytest.raises(ladybug4j.QueryCancelledError):
        interrupted.get_as_arrow()
    assert untouched.get_as_arrow().num_rows == BULK_ROWS


def test_interrupt_on_a_closed_connection_does_nothing(bulk):
    connection = ladybug4j.Connection(bulk)
    result = connection.execute(BULK_QUERY)
    connection.close()
    connection.interrupt()
    assert result._state.closed
