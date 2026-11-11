"""Text of node, relationship and path values in the native Ladybug shell form.

A column holds node or relationship values when its Arrow field metadata has the
``ladybug4j.graph_value`` entry (``node`` or ``rel``), and paths when the entry is ``path``; a
list column whose element field carries ``node`` or ``rel`` holds lists of them, such as
``nodes(p)``. The values themselves are plain structs and lists. The TUI grid and the console
writers use this module; it sees only pyarrow values.
"""

from __future__ import annotations

import datetime
import math

import pyarrow as pa

GRAPH_VALUE_KEY = b"ladybug4j.graph_value"
_NODE_BASE = 2  # _ID, _LABEL
_REL_BASE = 4  # _SRC, _DST, _LABEL, _ID
_KINDS = {b"node": "node", b"rel": "rel", b"path": "path"}
_LIST_KINDS = {"node": "node list", "rel": "rel list"}


_NAIVE_EPOCH = datetime.datetime(1970, 1, 1)
_UTC_EPOCH = datetime.datetime(1970, 1, 1, tzinfo=datetime.timezone.utc)
_MICROSECOND = datetime.timedelta(microseconds=1)
_INT64_BITS = 1 << 64
_MICROS_PER_DAY = 86_400_000_000
_MICROS_PER_UNIT = {"s": 1_000_000, "ms": 1_000, "us": 1}


def timestamp_text(value: int, arrow_type: pa.TimestampType) -> str:
    """Native Ladybug's text of a timestamp's integer count in ``arrow_type``'s unit, such as
    ``2020-01-01 00:00:00.5`` or ``1970-01-01 00:00:00+00`` for a ``UTC`` timestamp.

    It works for every stored value, which ``datetime`` cannot hold. As native ``v0.22.1`` prints
    them: nanoseconds are truncated to microseconds, seconds and milliseconds are scaled to
    microseconds with 64-bit two's-complement wraparound, the date floors by day, a year before 1
    prints as ``1 - year`` followed by `` (BC)`` after the date, and the fraction drops trailing
    zeros::

        >>> timestamp_text(1500, pa.timestamp("ns"))
        '1970-01-01 00:00:00.000001'
    """
    unit = arrow_type.unit
    if unit == "ns":
        micros = abs(value) // 1000 * (1 if value >= 0 else -1)
    else:
        micros = (value * _MICROS_PER_UNIT[unit] + (1 << 63)) % _INT64_BITS - (1 << 63)
    days, time = divmod(micros, _MICROS_PER_DAY)
    seconds, fraction = divmod(time, 1_000_000)
    text = f"{_date_text(days)} {seconds // 3600:02d}:{seconds // 60 % 60:02d}:{seconds % 60:02d}"
    if fraction:
        text += "." + f"{fraction:06d}".rstrip("0")
    return text + ("+00" if arrow_type.tz is not None else "")


def _date_text(days: int) -> str:
    """Native's text of a day count since 1970-01-01 in the proleptic Gregorian calendar."""
    shifted = days + 719_468  # days from 0000-03-01
    era, day_of_era = divmod(shifted, 146_097)
    year_of_era = (day_of_era - day_of_era // 1460 + day_of_era // 36_524 - day_of_era // 146_096) // 365
    day_of_year = day_of_era - (365 * year_of_era + year_of_era // 4 - year_of_era // 100)
    month_index = (5 * day_of_year + 2) // 153
    day = day_of_year - (153 * month_index + 2) // 5 + 1
    month = month_index + 3 if month_index < 10 else month_index - 9
    year = year_of_era + era * 400 + (1 if month <= 2 else 0)
    if year <= 0:
        return f"{1 - year:04d}-{month:02d}-{day:02d} (BC)"
    return f"{year:04d}-{month:02d}-{day:02d}"


def _has_timestamp(arrow_type: pa.DataType) -> bool:
    if pa.types.is_timestamp(arrow_type):
        return True
    return any(_has_timestamp(arrow_type.field(index).type) for index in range(arrow_type.num_fields))


def python_values(array: pa.Array | pa.ChunkedArray) -> list[object]:
    """The values of ``array`` as Python objects, like ``array.to_pylist()``, but with every
    timestamp, also inside lists, structs and nodes, as Ladybug's own text.

    Unlike ``to_pylist()``, this works for every stored timestamp, including years before 1 or
    after 9999 and nanoseconds, which ``datetime`` cannot hold::

        >>> python_values(table.column("t"))
        ['2020-01-01 00:00:00.5', '0001-01-01 (BC) 00:00:00', None]
    """
    if isinstance(array, pa.ChunkedArray):
        return [value for chunk in array.chunks for value in python_values(chunk)]
    arrow_type = array.type
    if not _has_timestamp(arrow_type):
        return array.to_pylist()
    if pa.types.is_timestamp(arrow_type):
        counts = array.view(pa.int64()).to_pylist()
        return [None if count is None else timestamp_text(count, arrow_type) for count in counts]
    if pa.types.is_union(arrow_type):
        return _union_values(array)
    valid = array.is_valid().to_pylist()
    if pa.types.is_struct(arrow_type):
        names = [arrow_type.field(index).name for index in range(arrow_type.num_fields)]
        children = [python_values(array.field(index)) for index in range(arrow_type.num_fields)]
        return [
            dict(zip(names, (child[row] for child in children))) if valid[row] else None
            for row in range(len(array))
        ]
    if pa.types.is_fixed_size_list(arrow_type):
        size = arrow_type.list_size
        elements = python_values(array.values.slice(array.offset * size, len(array) * size))
        return [elements[row * size : (row + 1) * size] if valid[row] else None for row in range(len(array))]
    # A list, large list or map: offsets into the child, which is read only over their range.
    offsets = array.offsets.to_pylist()
    elements = python_values(array.values.slice(offsets[0], offsets[-1] - offsets[0]))
    if pa.types.is_map(arrow_type):
        elements = [(entry["key"], entry["value"]) for entry in elements]
    return [
        elements[offsets[row] - offsets[0] : offsets[row + 1] - offsets[0]] if valid[row] else None
        for row in range(len(array))
    ]


def _union_values(array: pa.UnionArray) -> list[object]:
    """Each row's member value; a dense union addresses its member through its offsets, a sparse
    one by row."""
    # pyarrow's type_codes and offsets ignore a slice's offset; read the buffers from their start.
    start, end = array.offset, array.offset + len(array)
    buffers = array.buffers()
    codes = pa.Array.from_buffers(pa.int8(), end, [None, buffers[1]]).to_pylist()[start:]
    child_of = {code: index for index, code in enumerate(array.type.type_codes)}
    members = [python_values(array.field(index)) for index in range(array.type.num_fields)]
    if array.type.mode == "dense":
        positions = pa.Array.from_buffers(pa.int32(), end, [None, buffers[2]]).to_pylist()[start:]
    else:
        positions = list(range(start, end))
    return [members[child_of[code]][position] for code, position in zip(codes, positions)]


def graph_kind(field: pa.Field | None) -> str | None:
    """``"node"``, ``"rel"`` or ``"path"`` for a field of those values, ``"node list"`` or
    ``"rel list"`` for a list field of node or relationship values, else ``None``; an entry with
    any other value does not mark a graph value, so the column keeps its plain form."""
    if field is None:
        return None
    if field.metadata:
        kind = _KINDS.get(field.metadata.get(GRAPH_VALUE_KEY))
        if kind is not None:
            return kind
    if pa.types.is_list(field.type) or pa.types.is_large_list(field.type):
        element = field.type.value_field
        if element.metadata:
            return _LIST_KINDS.get(_KINDS.get(element.metadata.get(GRAPH_VALUE_KEY)))
    return None


def graph_value_text(value: object, field: pa.Field) -> str | None:
    """The native shell text of a node, relationship or path value, or of a list of nodes or
    relationships, read from a column of ``field``.

    Returns ``None`` when ``field`` holds none of these, or ``value`` is null, so the caller keeps
    its own text for every other value::

        >>> graph_value_text(table.column(0)[0].as_py(), table.schema.field(0))
        '{_ID: 0:1, _LABEL: P, id: 1}'
    """
    kind = graph_kind(field)
    if kind is None or not isinstance(value, list if kind in _LIST_KINDS.values() else dict):
        return None
    return graph_text(value, kind)


def graph_text(value: dict | list, kind: str) -> str:
    """One value as the native shell prints it, without the null properties of its nodes and
    relationships.

    A node reads ``{_ID: 0:1, _LABEL: P, id: 1}``; a relationship reads
    ``(0:0)-{_LABEL: R, _ID: 2:0, w: 5}->(0:1)``; a list of them reads ``[{...},{...}]``; a path
    reads ``{_NODES: [{...},{...}], _RELS: [(0:0)-{...}->(0:1)]}``.
    """
    if kind == "path":
        return (
            "{_NODES: "
            + graph_text(value["_NODES"], "node list")
            + ", _RELS: "
            + graph_text(value["_RELS"], "rel list")
            + "}"
        )
    if kind in ("node list", "rel list"):
        element = kind.split(" ")[0]
        return (
            "["
            + ",".join("" if entry is None else graph_text(entry, element) for entry in value)
            + "]"
        )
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
    if isinstance(value, datetime.datetime):
        # A timestamp read through to_pylist(); python_values gives every timestamp as text.
        if value.utcoffset() is None:
            return timestamp_text((value - _NAIVE_EPOCH) // _MICROSECOND, pa.timestamp("us"))
        return timestamp_text((value - _UTC_EPOCH) // _MICROSECOND, pa.timestamp("us", "UTC"))
    if isinstance(value, datetime.date):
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
