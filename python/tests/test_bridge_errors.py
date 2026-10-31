"""Java failures arrive as package errors without any Java cause, context, or trace."""

from __future__ import annotations

import pytest

import ladybug4j
from conftest import BENCHMARK_DB
from ladybug4j import _bridge


@pytest.fixture
def connection(jvm):
    with ladybug4j.Database(BENCHMARK_DB) as database, ladybug4j.Connection(database) as connection:
        yield connection


def test_a_syntax_error_is_a_query_error_with_the_client_span(connection):
    with pytest.raises(ladybug4j.QueryError) as raised:
        connection.execute("MATCH (n RETURN n")
    error = raised.value
    assert error.code == "LBJ-client-parser"
    assert error.message.startswith("Parser exception:")
    assert error.span is not None and 0 <= error.span[0] < error.span[1] <= len("MATCH (n RETURN n")
    assert error.__cause__ is None and error.__context__ is None


def test_an_unsupported_clause_is_an_unsupported_feature_error(connection):
    with pytest.raises(ladybug4j.UnsupportedFeatureError) as raised:
        connection.execute(
            "MATCH (a:Person)-[:knows]->(b:Person)-[:knows]->(c:Person), (a)-[:knows]->(c) RETURN a.ID, b.ID, c.ID"
        )
    assert raised.value.code == "LBJ-processor-intersect"


def test_an_unexpected_java_throwable_is_a_java_error_logged_with_its_trace(jvm):
    import jpype

    with pytest.raises(ladybug4j.Ladybug4jError) as raised:
        _bridge.call(lambda: jpype.JClass("java.lang.Integer").parseInt("not a number"))
    error = raised.value
    assert type(error) is ladybug4j.Ladybug4jError
    assert error.code == "LBJ-python-java-error"
    assert "java.lang.NumberFormatException" in error.message and str(jvm) in error.message
    assert error.__cause__ is None and error.__context__ is None
    for handler in _bridge.logger.handlers:
        handler.flush()
    log = (jvm / "python.log").read_text()
    assert "unexpected Java failure java.lang.NumberFormatException" in log
    assert "at java.base/java.lang.Integer.parseInt" in log or "java.lang.Integer.parseInt" in log
