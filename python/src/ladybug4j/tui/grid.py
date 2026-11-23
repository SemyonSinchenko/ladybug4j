"""The results grid: a Line API view over the Arrow batches of one result.

The grid keeps the batches as read and converts a cell into text only when it is drawn or
sampled for the column widths, so a large result never becomes Python objects wholesale.
"""

from __future__ import annotations

import datetime
from array import array
from bisect import bisect_right

import pyarrow as pa
import pyarrow.compute as pc
from rich.cells import cell_len, set_cell_size
from rich.segment import Segment
from rich.style import Style
from textual.geometry import Size
from textual.scroll_view import ScrollView
from textual.strip import Strip

from ladybug4j import graph_value_text, interval_value_texts, python_values

from . import keys
from .status import Shown

MAX_COLUMN_WIDTH = 40
WIDTH_SAMPLE_ROWS = 200
SEPARATOR = " │ "
# Converted cells kept for redraws; cleared when it grows beyond this many.
CELL_CACHE_LIMIT = 8192

_HEADER_STYLE = Style(bold=True, underline=True)
_NULL_STYLE = Style(dim=True, italic=True)
_ERROR_STYLE = Style(color="red")
_SEPARATOR_STYLE = Style(dim=True)
_CONTROL = {code: f"\\x{code:02x}" for code in [*range(0x20), 0x7F]} | {
    ord("\n"): "\\n",
    ord("\r"): "\\r",
    ord("\t"): "\\t",
}


def cell_text(value: object, array_type: pa.DataType, field: pa.Field | None = None) -> str:
    """The text of one non-null converted cell; a node, relationship or path value, or a list of
    nodes or relationships, recognized from its column's field metadata, in the native shell
    form. Timestamps and intervals arrive as their native text."""
    graph = None if field is None else graph_value_text(value, field)
    if graph is not None:
        return graph.translate(_CONTROL)
    if isinstance(value, str):
        return value.translate(_CONTROL)
    if isinstance(value, (bool, int, float)):
        return str(value)
    if isinstance(value, (datetime.datetime, datetime.date, datetime.time)):
        return value.isoformat()
    try:
        return pa.array([value], array_type).cast(pa.string())[0].as_py().translate(_CONTROL)
    except (pa.ArrowException, TypeError, ValueError):
        return str(value).translate(_CONTROL)


def _fit(text: str, width: int) -> str:
    """``text`` padded or cut to ``width`` terminal cells, a cut marked with an ellipsis."""
    if cell_len(text) <= width:
        return set_cell_size(text, width)
    return set_cell_size(text, width - 1) + "…"


class ResultGrid(ScrollView, can_focus=True):
    """Column names on a pinned header line and the rows of the read batches below it; or a
    message, such as an error, instead of a result."""

    BINDINGS = keys.bindings(keys.RESULTS)
    DEFAULT_CSS = """
    ResultGrid {
        height: 1fr;
    }
    """

    def __init__(self, **kwargs) -> None:
        super().__init__(**kwargs)
        self._schema: pa.Schema | None = None
        self._batches: list[pa.RecordBatch] = []
        self._starts = array("q", [0])
        self._widths: list[int] = []
        self._sampled_rows = 0
        self._cells: dict[tuple[int, int], tuple[str, Style | None]] = {}
        self._message: list[str] | None = None
        # The test seam for "only drawn cells are converted".
        self.converted_cells = 0

    @property
    def row_count(self) -> int:
        return self._starts[-1]

    def shown(self) -> Shown:
        """The shown rows and batches and the bytes of their buffers."""
        return Shown(self.row_count, len(self._batches), sum(batch.get_total_buffer_size() for batch in self._batches))

    def clear(self) -> None:
        """Drops the result or message and every batch."""
        self._schema = None
        self._batches = []
        self._starts = array("q", [0])
        self._widths = []
        self._sampled_rows = 0
        self._cells.clear()
        self._message = None
        self._resize()

    def show_message(self, text: str) -> None:
        """Shows ``text``, line by line, instead of a result."""
        self.clear()
        self._message = text.splitlines() or [""]
        self._resize()

    def show_schema(self, schema: pa.Schema) -> None:
        """Starts a result with ``schema``'s column names and no rows."""
        self.clear()
        self._schema = schema
        self._widths = [min(max(cell_len(name), 1), MAX_COLUMN_WIDTH) for name in schema.names]
        self._resize()

    def add_batch(self, batch: pa.RecordBatch) -> None:
        """Appends ``batch``'s rows; the grid keeps the batch as it is."""
        if batch.num_rows == 0:
            return
        self._batches.append(batch)
        self._starts.append(self._starts[-1] + batch.num_rows)
        self._sample_widths()
        self._widen_integer_columns(batch)
        self._resize()

    def _sample_widths(self) -> None:
        end = min(self.row_count, WIDTH_SAMPLE_ROWS)
        for row in range(self._sampled_rows, end):
            for column in range(len(self._widths)):
                width = min(cell_len(self._cell(row, column)[0]), MAX_COLUMN_WIDTH)
                if width > self._widths[column]:
                    self._widths[column] = width
        self._sampled_rows = end

    def _widen_integer_columns(self, batch: pa.RecordBatch) -> None:
        """Fits integer columns to every batch's extremes, so later rows are not cut; this
        converts two scalars per column and batch, not the cells."""
        for column, array_ in enumerate(batch.columns):
            if not pa.types.is_integer(array_.type) or array_.null_count == len(array_):
                continue
            extremes = pc.min_max(array_)
            width = max(len(str(extremes["min"].as_py())), len(str(extremes["max"].as_py())))
            self._widths[column] = max(self._widths[column], min(width, MAX_COLUMN_WIDTH))

    def _resize(self) -> None:
        if self._message is not None:
            self.virtual_size = Size(max(cell_len(line) for line in self._message), len(self._message))
        elif self._schema is None:
            self.virtual_size = Size(0, 0)
        else:
            width = sum(self._widths) + len(SEPARATOR) * max(len(self._widths) - 1, 0)
            self.virtual_size = Size(width, self.row_count + 1)
        self.refresh()

    def _cell(self, row: int, column: int) -> tuple[str, Style | None]:
        key = (row, column)
        cached = self._cells.get(key)
        if cached is not None:
            return cached
        index = bisect_right(self._starts, row) - 1
        batch = self._batches[index]
        array_ = batch.column(column)
        one_row = array_.slice(row - self._starts[index], 1)
        field = batch.schema.field(column)
        interval_texts = interval_value_texts(one_row, field)
        value = python_values(one_row)[0] if interval_texts is None else interval_texts[0]
        self.converted_cells += 1
        cell = ("null", _NULL_STYLE) if value is None else (cell_text(value, array_.type, field), None)
        if len(self._cells) >= CELL_CACHE_LIMIT:
            self._cells.clear()
        self._cells[key] = cell
        return cell

    def render_line(self, y: int) -> Strip:
        scroll_x, scroll_y = self.scroll_offset
        width = self.size.width
        if self._message is not None:
            line = scroll_y + y
            if line >= len(self._message):
                return Strip.blank(width)
            return Strip([Segment(self._message[line], _ERROR_STYLE)]).crop_extend(scroll_x, scroll_x + width, None)
        if self._schema is None:
            return Strip.blank(width)
        if y == 0:
            return self._line(None, scroll_x, width)
        row = scroll_y + y - 1
        if row >= self.row_count:
            return Strip.blank(width)
        return self._line(row, scroll_x, width)

    def _line(self, row: int | None, scroll_x: int, width: int) -> Strip:
        """The header (``row`` ``None``) or a row, converting only columns inside the view."""
        segments: list[Segment] = []
        left = 0
        first_left = None
        for column, column_width in enumerate(self._widths):
            right = left + column_width
            if right > scroll_x and left < scroll_x + width:
                if first_left is None:
                    first_left = left
                elif segments:
                    segments.append(Segment(SEPARATOR, _SEPARATOR_STYLE))
                text, style = (self._schema.names[column], _HEADER_STYLE) if row is None else self._cell(row, column)
                segments.append(Segment(_fit(text, column_width), style))
            elif first_left is not None:
                break
            left = right + len(SEPARATOR)
        if first_left is None:
            return Strip.blank(width)
        start = scroll_x - first_left
        if start < 0:  # The view starts inside the separator before the first visible column.
            segments.insert(0, Segment(" " * -start))
            start = 0
        return Strip(segments).crop_extend(start, start + width, None)
