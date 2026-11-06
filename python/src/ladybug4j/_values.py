"""Text of node and relationship values in the native Ladybug shell form.

A column holds node or relationship values when its Arrow field metadata has the
``ladybug4j.graph_value`` entry (``node`` or ``rel``); the values themselves are plain structs.
The TUI grid and the console writers use this module; it sees only pyarrow values.
"""

from __future__ import annotations

import datetime
import math

import pyarrow as pa

GRAPH_VALUE_KEY = b"ladybug4j.graph_value"
_NODE_BASE = 2  # _ID, _LABEL
_REL_BASE = 4  # _SRC, _DST, _LABEL, _ID
_KINDS = {b"node": "node", b"rel": "rel"}


def graph_kind(field: pa.Field | None) -> str | None:
    """``"node"`` or ``"rel"`` for a field of node or relationship values, else ``None``; an
    entry with any other value does not mark a graph value, so the column keeps its struct form."""
    if field is None or not field.metadata:
        return None
    return _KINDS.get(field.metadata.get(GRAPH_VALUE_KEY))


def graph_value_text(value: object, field: pa.Field) -> str | None:
    """The native shell text of a node or relationship value read from a column of ``field``.

    Returns ``None`` when ``field`` does not hold node or relationship values, or ``value`` is
    null, so the caller keeps its own text for every other value::

        >>> graph_value_text(table.column(0)[0].as_py(), table.schema.field(0))
        '{_ID: 0:1, _LABEL: P, id: 1}'
    """
    kind = graph_kind(field)
    if kind is None or not isinstance(value, dict):
        return None
    return graph_text(value, kind)


def graph_text(value: dict, kind: str) -> str:
    """One value as the native shell prints it, without its null properties.

    A node reads ``{_ID: 0:1, _LABEL: P, id: 1}``; a relationship reads
    ``(0:0)-{_LABEL: R, _ID: 2:0, w: 5}->(0:1)``.
    """
    items = list(value.items())
    if kind == "node":
        return "{" + _fields(items, 0, _NODE_BASE) + "}"
    src, dst = items[0][1], items[1][1]
    return f"({_text(src)})-{{{_fields(items, 2, _REL_BASE)}}}->({_text(dst)})"


def _fields(items: list, first: int, properties: int) -> str:
    parts = []
    for index in range(first, len(items)):
        name, field = items[index]
        if index >= properties and field is None:
            continue
        parts.append(f"{name}: {_text(field)}")
    return ", ".join(parts)


def _text(value: object) -> str:
    """A field value in the native shell form; a null prints as the empty text."""
    if value is None:
        return ""
    if isinstance(value, bool):
        return "True" if value else "False"
    if isinstance(value, dict):
        if list(value) == ["offset", "table"]:
            return f"{value['table']}:{value['offset']}"
        return "{" + ", ".join(f"{name}: {_text(field)}" for name, field in value.items()) + "}"
    if isinstance(value, list):
        if all(isinstance(entry, tuple) and len(entry) == 2 for entry in value) and value:
            return "{" + ", ".join(f"{_text(k)}={_text(v)}" for k, v in value) + "}"
        return "[" + ",".join(_text(element) for element in value) + "]"
    if isinstance(value, (datetime.date, datetime.datetime)):
        return value.isoformat()
    if isinstance(value, float):
        return _fixed(value)
    return str(value)


def _fixed(value: float) -> str:
    """Native ``std::to_string``, C ``printf("%f")``: six decimals of the exact value, ``-0.000000``
    for negative zero, ``inf``/``-inf``, and ``nan``/``-nan`` by the sign bit. A FLOAT arrives
    widened to a Python float exactly, as native promotes it to double before formatting."""
    sign = "-" if math.copysign(1.0, value) < 0 else ""
    if math.isnan(value):
        return sign + "nan"
    if math.isinf(value):
        return sign + "inf"
    return sign + "%f" % abs(value)


def finite_or_text(value: float | None) -> float | str | None:
    """JSON has no form for non-finite floats; they become ``"NaN"``, ``"Infinity"``, ``"-Infinity"``."""
    if value is None or math.isfinite(value):
        return value
    if math.isnan(value):
        return "NaN"
    return "Infinity" if value > 0 else "-Infinity"


def json_ready(value: object) -> object:
    """``value`` with dates as ISO text and non-finite floats as text, so a value dict serializes
    as a JSON object."""
    if isinstance(value, dict):
        return {name: json_ready(field) for name, field in value.items()}
    if isinstance(value, list):
        return [json_ready(element) for element in value]
    if isinstance(value, tuple):
        return [json_ready(element) for element in value]
    if isinstance(value, (datetime.date, datetime.datetime)):
        return value.isoformat()
    if isinstance(value, float):
        return finite_or_text(value)
    return value
