"""Writers that render one ``pyarrow.Table`` to a binary stream for the console command.

Each writer takes the whole table and a binary stream such as ``sys.stdout.buffer``. They
format values only; no engine behavior lives here.
"""

from __future__ import annotations

import json
import math
from collections.abc import Callable
from typing import BinaryIO

import pyarrow as pa
import pyarrow.compute as pc
import pyarrow.csv as pa_csv
import pyarrow.ipc as pa_ipc

FORMATS = ("table", "csv", "json", "arrow")


def _text(column: pa.ChunkedArray) -> list[str | None]:
    """The values of ``column`` as text, through Arrow's cast to string where it has one."""
    try:
        return pc.cast(column, pa.large_string()).to_pylist()
    except (pa.ArrowNotImplementedError, pa.ArrowInvalid):
        # Nested values, such as internal IDs, have no Arrow cast to string.
        return [None if value is None else json.dumps(value, ensure_ascii=False, default=str) for value in column.to_pylist()]


def write_table(table: pa.Table, out: BinaryIO) -> None:
    """Aligned text: a header, a dashed rule, and one line per row; nulls are empty cells."""
    names = table.column_names
    columns = [["" if value is None else value for value in _text(column)] for column in table.columns]
    widths = [max([len(name), *(len(value) for value in values)]) for name, values in zip(names, columns)]
    lines = [
        " | ".join(name.ljust(width) for name, width in zip(names, widths)),
        "-+-".join("-" * width for width in widths),
    ]
    for row in range(table.num_rows):
        lines.append(" | ".join(values[row].ljust(width) for values, width in zip(columns, widths)))
    out.write("".join(line.rstrip() + "\n" for line in lines).encode("utf-8"))


def _csv_column(column: pa.ChunkedArray) -> pa.ChunkedArray | pa.Array:
    kind = column.type
    if pa.types.is_nested(kind) or pa.types.is_dictionary(kind):
        return pa.array(_text(column), pa.large_string())
    return column


def write_csv(table: pa.Table, out: BinaryIO) -> None:
    """RFC 4180 CSV with a header row; strings are quoted with embedded quotes doubled, and
    nulls are empty fields."""
    converted = pa.table([_csv_column(column) for column in table.columns], names=table.column_names)
    pa_csv.write_csv(converted, out)


def _json_column(column: pa.ChunkedArray) -> list[object]:
    kind = column.type
    if pa.types.is_boolean(kind) or pa.types.is_integer(kind) or pa.types.is_string(kind) or pa.types.is_large_string(kind):
        return column.to_pylist()
    if pa.types.is_floating(kind):
        return [_finite_or_text(value) for value in column.to_pylist()]
    if pa.types.is_decimal(kind) and kind.scale == 0:
        # INT128 results arrive as decimal128(38, 0); JSON writes them as exact integers.
        return [None if value is None else int(value) for value in column.to_pylist()]
    return _text(column)


def _finite_or_text(value: float | None) -> float | str | None:
    """JSON has no form for non-finite floats; they become ``"NaN"``, ``"Infinity"``, ``"-Infinity"``."""
    if value is None or math.isfinite(value):
        return value
    if math.isnan(value):
        return "NaN"
    return "Infinity" if value > 0 else "-Infinity"


def write_json(table: pa.Table, out: BinaryIO) -> None:
    """JSON Lines: one object per row keyed by column name, with ``null`` for nulls."""
    names = table.column_names
    columns = [_json_column(column) for column in table.columns]
    for row in range(table.num_rows):
        record = {name: values[row] for name, values in zip(names, columns)}
        out.write((json.dumps(record, ensure_ascii=False, allow_nan=False) + "\n").encode("utf-8"))


def write_arrow(table: pa.Table, out: BinaryIO) -> None:
    """One Arrow IPC stream: the schema, then each non-empty chunk as one batch."""
    with pa_ipc.new_stream(out, table.schema) as writer:
        for batch in table.to_batches():
            if batch.num_rows:
                writer.write_batch(batch)


WRITERS: dict[str, Callable[[pa.Table, BinaryIO], None]] = {
    "table": write_table,
    "csv": write_csv,
    "json": write_json,
    "arrow": write_arrow,
}
