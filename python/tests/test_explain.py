"""Connection.explain: the physical plan and the code generation report as text."""

from __future__ import annotations

import pytest

import ladybug4j
from conftest import BENCHMARK_DB, SMOKE_QUERY, client_results
from ladybug4j import _bridge, _stream


@pytest.fixture
def java_lines(monkeypatch) -> list[list[str]]:
    """The ``line`` rows Java exported for each explain call, read from a copy of its stream."""
    recorded: list[list[str]] = []
    real_explain = _bridge.explain

    def recording_explain(session, query, mode, address, time_zone="UTC"):
        copy = _stream.import_filled(
            lambda copy_address: real_explain(session, query, mode, copy_address, time_zone)
        ).read_all()
        recorded.append(copy.column("line").to_pylist())
        real_explain(session, query, mode, address, time_zone)

    monkeypatch.setattr(_bridge, "explain", recording_explain)
    return recorded


@pytest.fixture
def database(jvm):
    with ladybug4j.Database(BENCHMARK_DB) as database:
        yield database


@pytest.fixture
def connection(database):
    with ladybug4j.Connection(database) as connection:
        yield connection


def test_the_physical_plan(database, connection, java_lines):
    text = connection.explain(SMOKE_QUERY)
    assert text == "\n".join(java_lines[-1])
    assert text.startswith("PHYSICAL PLAN") and "SCAN_NODE_TABLE" in text
    assert list(connection._results) == []
    assert client_results(database)[1] == []


def test_the_code_generation_report_differs_from_the_plan(connection):
    report = connection.explain(SMOKE_QUERY, codegen=True)
    assert report.startswith("CODEGEN ") and "PIPELINE 0" in report
    assert report != connection.explain(SMOKE_QUERY)


def test_a_syntax_error_raises_the_parser_error(connection):
    with pytest.raises(ladybug4j.QueryError) as raised:
        connection.explain("MATCH (p:Person RETURN p")
    assert raised.value.code == "LBJ-client-parser"


def test_a_closed_connection_raises(connection):
    connection.close()
    with pytest.raises(ladybug4j.Ladybug4jError) as raised:
        connection.explain(SMOKE_QUERY)
    assert raised.value.code == "LBJ-python-connection-closed"
