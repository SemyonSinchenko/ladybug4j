"""Database.catalog and Database.completions: the schema and completion tables."""

from __future__ import annotations

import json

import pytest

import ladybug4j
from conftest import BENCHMARK_DB, REPOSITORY, client_results
from ladybug4j import _bridge

MANIFEST = REPOSITORY / "fixtures/native-v49/optimizer/optimizer-fixture-manifest.json"


def fixture_tables() -> tuple[set[str], set[str]]:
    """The node and relationship table names of the benchmark fixture, from its manifest."""
    database = json.loads(MANIFEST.read_text())["database"]
    return set(database["nodeTables"]), set(database["relationships"])


@pytest.fixture
def benchmark(jvm):
    with ladybug4j.Database(BENCHMARK_DB) as database:
        yield database


def test_the_catalog_has_the_person_table_and_its_primary_key(benchmark):
    table = benchmark.catalog()
    assert table.column_names == ["table", "kind", "property", "type", "support", "primary_key", "index_mode"]
    person = [row for row in table.to_pylist() if row["table"] == "Person"]
    assert person and {row["kind"] for row in person} == {"NODE"}
    [key] = [row for row in person if row["primary_key"]]
    assert key["property"] == "ID"
    assert key["index_mode"] in ("NATIVE", "REBUILT", "SCAN")
    assert {"firstName", "lastName"} <= {row["property"] for row in person}


def test_every_table_of_the_fixture_appears_with_its_kind(benchmark):
    rows = benchmark.catalog().to_pylist()
    nodes, relationships = fixture_tables()
    assert {row["table"] for row in rows if row["kind"] == "NODE"} == nodes
    assert {row["table"] for row in rows if row["kind"] == "REL"} == relationships


def test_the_catalog_outlives_the_database_and_holds_no_result_memory(jvm):
    with ladybug4j.Database(BENCHMARK_DB) as database:
        table = database.catalog()
        del table
        assert client_results(database)[1] == []
        table = database.catalog()
    assert table.num_rows > 0 and table.column("table").to_pylist()


def test_a_closed_database_raises(jvm):
    database = ladybug4j.Database(BENCHMARK_DB)
    database.close()
    for call in (database.catalog, lambda: database.completions("RETURN", 0)):
        with pytest.raises(ladybug4j.Ladybug4jError) as raised:
            call()
        assert raised.value.code == "LBJ-python-database-closed"


@pytest.mark.parametrize(
    ("text", "cursor", "candidate", "kind", "start"),
    [("MATCH (n:Per", 12, "Person", "LABEL", 9), ("MATCH (n) RET", 13, "RETURN", "KEYWORD", 10)],
)
def test_completions(benchmark, text, cursor, candidate, kind, start):
    table = benchmark.completions(text, cursor)
    assert table.column_names == ["candidate", "kind", "replace_start"]
    assert {"candidate": candidate, "kind": kind, "replace_start": start} in table.to_pylist()


def test_non_ascii_text_before_the_word_keeps_str_offsets(benchmark):
    text = "MATCH (n:Person) WHERE n.lastName = '日本ü' RETURN n.fir"
    rows = benchmark.completions(text, len(text)).to_pylist()
    assert {"candidate": "firstName", "kind": "PROPERTY", "replace_start": len(text) - 3} in rows
    assert all(text[row["replace_start"] : len(text)] == "fir" for row in rows)


def test_malformed_text_never_raises(benchmark):
    table = benchmark.completions("MATCH (n:)) WHERE", 17)
    assert table.column_names == ["candidate", "kind", "replace_start"]


@pytest.mark.parametrize(
    ("text", "cursor"),
    [("RETURN", 7), ("RETURN", -1), ("RETURN", True), ("RETURN", 2.0), ("RETURN", None), (b"RETURN", 0), (None, 0)],
    ids=["past-the-end", "negative", "bool", "float", "none", "bytes", "none-text"],
)
def test_invalid_arguments_raise_before_java(benchmark, monkeypatch, text, cursor):
    calls = []
    monkeypatch.setattr(_bridge, "completions", lambda *arguments: calls.append(arguments))
    with pytest.raises(ladybug4j.Ladybug4jError) as raised:
        benchmark.completions(text, cursor)
    assert raised.value.code == "LBJ-python-invalid-argument"
    assert calls == []
