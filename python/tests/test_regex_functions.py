"""Change 156.1: native's regex functions through the packaged jar."""

from __future__ import annotations

import ladybug4j
from conftest import BENCHMARK_DB


def test_regex_functions_return_native_values(jvm):
    with ladybug4j.Database(BENCHMARK_DB) as database:
        table = ladybug4j.Connection(database).execute(
            "RETURN regexp_replace('banana', 'a*', '-', 'g') AS r,"
            " regexp_extract_all('hello_world', '([a-z ]+)_?', 1) AS a,"
            " 'abc' =~ 'a.c' AS m"
        ).get_as_arrow()
    assert table.to_pylist() == [{"r": "-b-n-n-", "a": ["hello", "world"], "m": True}]
