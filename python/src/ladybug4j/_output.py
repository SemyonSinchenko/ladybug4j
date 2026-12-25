"""Writers that render a result to a binary stream for the console command, batch by batch.

``open_writer`` returns a writer for a schema and a binary stream such as ``sys.stdout.buffer``;
it writes each batch as it arrives, so output starts before the query ends and memory stays one
batch deep. The ``write_*`` functions render a whole table through the same writers. They format
values only; no engine behavior lives here.
"""

from __future__ import annotations

import json
from collections.abc import Callable
from typing import BinaryIO

import pyarrow as pa
import pyarrow.compute as pc
import pyarrow.csv as pa_csv
import pyarrow.ipc as pa_ipc

from ._values import finite_or_text, graph_kind, graph_text, interval_value_texts, json_ready, python_values

FORMATS = ("table", "csv", "json", "arrow")


def _text(column: pa.ChunkedArray, field: pa.Field | None = None) -> list[str | None]:
    """The values of ``column`` as text, through Arrow's cast to string where it has one; node,
    relationship and path values and their lists, and every value holding an interval, in the
    native shell form."""
    intervals = interval_value_texts(column, field)
    if intervals is not None:
        return intervals
    kind = graph_kind(field)
    if kind is not None:
        return [None if value is None else graph_text(value, kind) for value in python_values(column)]
    try:
        return pc.cast(column, pa.large_string()).to_pylist()
    except (pa.ArrowNotImplementedError, pa.ArrowInvalid):
        # Nested values, such as internal IDs, have no Arrow cast to string.
        return [None if value is None else json.dumps(value, ensure_ascii=False, default=str) for value in python_values(column)]


class _Writer:
    """Renders batches of one schema to ``out``; ``close`` ends the output."""

    def __init__(self, schema: pa.Schema, out: BinaryIO) -> None:
        self.schema = schema
        self.out = out

    def write_batch(self, batch: pa.RecordBatch) -> None:
        raise NotImplementedError

    def close(self) -> None:
        pass


class _TableWriter(_Writer):
    """Aligned text: a header, a dashed rule, and one line per row; nulls are empty cells.

    Column widths come from the header and the first non-empty batch; a later wider value
    widens its own line only, earlier lines are not re-aligned."""

    def __init__(self, schema: pa.Schema, out: BinaryIO) -> None:
        super().__init__(schema, out)
        self.widths: list[int] | None = None

    def write_batch(self, batch: pa.RecordBatch) -> None:
        if batch.num_rows == 0:
            return
        names = self.schema.names
        table = pa.Table.from_batches([batch], self.schema)
        columns = [["" if value is None else value for value in _text(column, field)] for column, field in zip(table.columns, self.schema)]
        lines = []
        if self.widths is None:
            self.widths = [max([len(name), *(len(value) for value in values)]) for name, values in zip(names, columns)]
            lines.extend(self._header())
        for row in range(batch.num_rows):
            lines.append(" | ".join(values[row].ljust(width) for values, width in zip(columns, self.widths)))
        self._emit(lines)

    def close(self) -> None:
        if self.widths is None:
            self.widths = [len(name) for name in self.schema.names]
            self._emit(self._header())

    def _header(self) -> list[str]:
        assert self.widths is not None
        return [
            " | ".join(name.ljust(width) for name, width in zip(self.schema.names, self.widths)),
            "-+-".join("-" * width for width in self.widths),
        ]

    def _emit(self, lines: list[str]) -> None:
        self.out.write("".join(line.rstrip() + "\n" for line in lines).encode("utf-8"))


def _csv_column(column: pa.ChunkedArray, field: pa.Field) -> pa.ChunkedArray | pa.Array:
    kind = column.type
    if pa.types.is_nested(kind) or pa.types.is_dictionary(kind) or pa.types.is_interval(kind):
        return pa.array(_text(column, field), pa.large_string())
    return column


class _CsvWriter(_Writer):
    """RFC 4180 CSV with a header row; strings are quoted with embedded quotes doubled, and
    nulls are empty fields."""

    def __init__(self, schema: pa.Schema, out: BinaryIO) -> None:
        super().__init__(schema, out)
        self.writer: pa_csv.CSVWriter | None = None

    def write_batch(self, batch: pa.RecordBatch) -> None:
        table = pa.Table.from_batches([batch], self.schema)
        converted = pa.table([_csv_column(column, field) for column, field in zip(table.columns, self.schema)], names=self.schema.names)
        if self.writer is None:
            self.writer = pa_csv.CSVWriter(self.out, converted.schema)
        self.writer.write_table(converted)

    def close(self) -> None:
        if self.writer is None:
            empty = pa.Table.from_batches([], self.schema)
            converted = pa.table([_csv_column(column, field) for column, field in zip(empty.columns, self.schema)], names=self.schema.names)
            self.writer = pa_csv.CSVWriter(self.out, converted.schema)
        self.writer.close()


def _json_column(column: pa.ChunkedArray, field: pa.Field) -> list[object]:
    if graph_kind(field) is not None:
        # A node, relationship or path value is an object keyed by field name; a list of them is
        # an array of such objects.
        return [json_ready(value) for value in python_values(column)]
    kind = column.type
    if pa.types.is_boolean(kind) or pa.types.is_integer(kind) or pa.types.is_string(kind) or pa.types.is_large_string(kind):
        return column.to_pylist()
    if pa.types.is_floating(kind):
        return [finite_or_text(value) for value in column.to_pylist()]
    if pa.types.is_decimal(kind) and kind.scale == 0:
        # INT128 results arrive as decimal128(38, 0); JSON writes them as exact integers.
        return [None if value is None else int(value) for value in column.to_pylist()]
    return _text(column)


class _JsonWriter(_Writer):
    """JSON Lines: one object per row keyed by column name, with ``null`` for nulls."""

    def write_batch(self, batch: pa.RecordBatch) -> None:
        names = self.schema.names
        table = pa.Table.from_batches([batch], self.schema)
        columns = [_json_column(column, field) for column, field in zip(table.columns, self.schema)]
        for row in range(batch.num_rows):
            record = {name: values[row] for name, values in zip(names, columns)}
            self.out.write((json.dumps(record, ensure_ascii=False, allow_nan=False) + "\n").encode("utf-8"))


class _ArrowWriter(_Writer):
    """One Arrow IPC stream: the schema, then each non-empty batch."""

    def __init__(self, schema: pa.Schema, out: BinaryIO) -> None:
        super().__init__(schema, out)
        self.writer = pa_ipc.new_stream(out, schema)

    def write_batch(self, batch: pa.RecordBatch) -> None:
        if batch.num_rows:
            self.writer.write_batch(batch)

    def close(self) -> None:
        self.writer.close()


_WRITER_TYPES: dict[str, type[_Writer]] = {
    "table": _TableWriter,
    "csv": _CsvWriter,
    "json": _JsonWriter,
    "arrow": _ArrowWriter,
}


def open_writer(output: str, schema: pa.Schema, out: BinaryIO) -> _Writer:
    """A writer of format ``output`` (one of ``FORMATS``) for batches of ``schema``."""
    return _WRITER_TYPES[output](schema, out)


def _whole(output: str) -> Callable[[pa.Table, BinaryIO], None]:
    def write(table: pa.Table, out: BinaryIO) -> None:
        writer = open_writer(output, table.schema, out)
        for batch in table.to_batches():
            writer.write_batch(batch)
        writer.close()

    return write


write_table = _whole("table")
write_csv = _whole("csv")
write_json = _whole("json")
write_arrow = _whole("arrow")
