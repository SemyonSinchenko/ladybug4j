"""Change 156.3: list values as query parameters."""

from __future__ import annotations

import pytest

import ladybug4j
from conftest import BENCHMARK_DB


@pytest.fixture(scope="module")
def connection(jvm):
    with ladybug4j.Database(BENCHMARK_DB) as database:
        yield ladybug4j.Connection(database)


def rows(connection, query, parameters):
    return connection.execute(query, parameters).get_as_arrow().to_pylist()


def test_unwind_a_list_parameter(connection):
    assert rows(connection, "UNWIND $p AS x RETURN x", {"p": [1, None, 3]}) == [
        {"x": 1},
        {"x": None},
        {"x": 3},
    ]
    assert rows(connection, "UNWIND $p AS x RETURN x", {"p": []}) == []


def test_lists_are_typed_as_ladybug_types_them(connection):
    assert rows(connection, "RETURN $p AS p", {"p": [1, 2.5]}) == [{"p": [1.0, 2.5]}]
    assert rows(connection, "RETURN $p AS p", {"p": ("a", 1, True)}) == [{"p": ["a", "1", "True"]}]
    assert rows(connection, "RETURN $p AS p", {"p": [[1], [], None]}) == [{"p": [[1], [], None]}]
    assert rows(connection, "RETURN 2 IN $p AS i, size($p) AS n", {"p": [1, 2]}) == [{"i": True, "n": 2}]


def test_incompatible_elements_fail(connection):
    with pytest.raises(ladybug4j.Ladybug4jError) as raised:
        connection.execute("RETURN $p", {"p": [1, True]})
    assert "INT64  is incompatible with BOOL" in str(raised.value)


def test_unsupported_elements_fail_before_prepare(connection):
    with pytest.raises(ladybug4j.UnsupportedFeatureError) as raised:
        connection.execute("RETURN $p", {"p": [{"a": 1}]})
    assert raised.value.code == "LBJ-main-client-parameter-types"
