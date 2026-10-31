"""No public function or method hands a JPype object to the caller."""

from __future__ import annotations

import pyarrow as pa
import pytest

import ladybug4j
from conftest import BENCHMARK_DB, SMOKE_QUERY
from ladybug4j import _jvm


def jpype_values(value, path="value") -> list[str]:
    found = []
    module = type(value).__module__ or ""
    if module.split(".")[0] in ("jpype", "_jpype") or hasattr(type(value), "class_"):
        found.append(f"{path} is {type(value)!r}")
    if isinstance(value, (list, tuple, set)):
        for index, item in enumerate(value):
            found += jpype_values(item, f"{path}[{index}]")
    elif isinstance(value, dict):
        for key, item in value.items():
            found += jpype_values(key, f"{path} key") + jpype_values(item, f"{path}[{key!r}]")
    elif isinstance(value, ladybug4j.Ladybug4jError):
        for attribute in ("code", "message", "span", "args", "__cause__", "__context__"):
            found += jpype_values(getattr(value, attribute), f"{path}.{attribute}")
    elif isinstance(value, (ladybug4j.Database, ladybug4j.Connection, ladybug4j.QueryResult)):
        for name, item in vars(value).items():
            if name != "_session" and not name.startswith("_finalizer"):
                found += jpype_values(item, f"{path}.{name}")
    return found


def test_every_public_call_returns_python_or_arrow_values(jvm):
    configuration = _jvm._state.configuration
    returned = {
        "start": ladybug4j.start(
            configuration.log_directory, configuration.log_level, configuration.jvm_options, configuration.max_memory
        )
    }
    with ladybug4j.Database(BENCHMARK_DB) as database:
        returned["database"] = database
        returned["database.path"] = database.path
        returned["database.repr"] = repr(database)
        returned["catalog"] = database.catalog()
        returned["completions"] = database.completions("MATCH (n:Per", 12)
        with ladybug4j.Connection(database) as connection:
            returned["connection"] = connection
            returned["explain"] = connection.explain(SMOKE_QUERY)
            returned["explain(codegen)"] = connection.explain(SMOKE_QUERY, codegen=True)
            with connection.execute(SMOKE_QUERY, profile=True) as result:
                returned["profiled"] = result.get_as_arrow()
                returned["get_profile"] = result.get_profile()
            with connection.execute(SMOKE_QUERY) as result:
                returned["result"] = result
                returned["get_column_names"] = result.get_column_names()
                returned["get_schema"] = result.get_schema()
                returned["get_as_arrow"] = result.get_as_arrow()
                returned["close"] = result.close()
            returned["get_as_arrow(1000)"] = connection.execute(SMOKE_QUERY).get_as_arrow(1000)
            returned["get_as_df"] = connection.execute(SMOKE_QUERY).get_as_df()
            returned["get_as_pl"] = connection.execute(SMOKE_QUERY).get_as_pl()
            triangle = "MATCH (a:Person)-[:knows]->(b:Person)-[:knows]->(c:Person), (a)-[:knows]->(c) RETURN a.ID"
            for failing in ("MATCH (n RETURN n", triangle):
                with pytest.raises(ladybug4j.Ladybug4jError) as raised:
                    connection.execute(failing)
                returned[failing] = raised.value
            with pytest.raises(ladybug4j.Ladybug4jError) as raised:
                ladybug4j.shutdown()
            returned["shutdown"] = raised.value
            returned["connection.close"] = connection.close()
        returned["database.close"] = database.close()
    assert isinstance(returned["get_as_arrow"], pa.Table)
    found = [problem for name, value in returned.items() for problem in jpype_values(value, name)]
    assert found == []


def test_the_detector_recognizes_jpype_objects(jvm):
    import jpype

    assert jpype_values(jpype.JString("x"))
    assert jpype_values([jpype.JClass("java.util.ArrayList")()])
    assert jpype_values(jpype.JLong(1))
