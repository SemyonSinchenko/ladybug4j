"""ResultGrid: rows across batches, null versus empty, scrolling, and lazy conversion."""

from __future__ import annotations

import asyncio

import pyarrow as pa
from textual.app import App, ComposeResult

from ladybug4j.tui.grid import WIDTH_SAMPLE_ROWS, ResultGrid


class GridApp(App):
    CSS = "ResultGrid { height: 21; width: 60; }"

    def compose(self) -> ComposeResult:
        yield ResultGrid()


def run_pilot(fill, check, size=(80, 24)) -> None:
    async def scenario():
        app = GridApp()
        async with app.run_test(size=size) as pilot:
            grid = app.query_one(ResultGrid)
            fill(grid)
            await pilot.pause()
            await check(grid, pilot)

    asyncio.run(scenario())


def batch(start: int, rows: int) -> pa.RecordBatch:
    return pa.record_batch(
        {"id": pa.array(range(start, start + rows), pa.int64()), "name": pa.array([f"n{i}" for i in range(start, start + rows)])}
    )


def line(grid: ResultGrid, y: int) -> str:
    return grid.render_line(y).text


def test_the_first_row_of_the_second_batch_shows_that_batch():
    first, second = batch(0, 30), batch(1000, 30)

    def fill(grid):
        grid.show_schema(first.schema)
        grid.add_batch(first)
        grid.add_batch(second)

    async def check(grid, pilot):
        assert line(grid, 0).split() == ["id", "│", "name"]
        assert line(grid, 1).split() == ["0", "│", "n0"]
        grid.scroll_to(y=30, animate=False)
        await pilot.pause()
        assert line(grid, 1).split() == ["1000", "│", "n1000"]
        assert line(grid, 0).split() == ["id", "│", "name"], "the header stays pinned"

    run_pilot(fill, check)


def test_null_and_empty_string_render_differently():
    data = pa.record_batch({"s": pa.array([None, "", "x\ny"], pa.large_utf8())})

    def fill(grid):
        grid.show_schema(data.schema)
        grid.add_batch(data)

    async def check(grid, pilot):
        null, empty, control = (grid.render_line(y) for y in (1, 2, 3))
        assert null.text.strip() == "null" and any(segment.style and segment.style.italic for segment in null)
        assert empty.text.strip() == ""
        assert control.text.strip() == "x\\ny"

    run_pilot(fill, check)


def test_an_empty_result_shows_only_the_header():
    schema = pa.schema([("a", pa.int64()), ("b", pa.string())])

    def fill(grid):
        grid.show_schema(schema)
        grid.add_batch(pa.record_batch({"a": pa.array([], pa.int64()), "b": pa.array([], pa.string())}))

    async def check(grid, pilot):
        assert line(grid, 0).split() == ["a", "│", "b"]
        assert all(line(grid, y).strip() == "" for y in range(1, 5))
        assert grid.row_count == 0

    run_pilot(fill, check)


def test_horizontal_scroll_reaches_the_last_column():
    data = pa.record_batch({f"column_{index:02d}": pa.array([index * 1000]) for index in range(20)})

    def fill(grid):
        grid.show_schema(data.schema)
        grid.add_batch(data)

    async def check(grid, pilot):
        assert "column_19" not in line(grid, 0)
        grid.scroll_to(x=grid.max_scroll_x, animate=False)
        await pilot.pause()
        assert line(grid, 0).rstrip().endswith("column_19")
        assert line(grid, 1).rstrip().endswith("19000")

    run_pilot(fill, check)


def test_long_values_are_cut_with_an_ellipsis():
    data = pa.record_batch({"s": pa.array(["x" * 100])})

    def fill(grid):
        grid.show_schema(data.schema)
        grid.add_batch(data)

    async def check(grid, pilot):
        assert line(grid, 1).rstrip() == "x" * 39 + "…"

    run_pilot(fill, check)


def test_only_drawn_cells_are_converted():
    batches = [batch(start, min(2048, 10_000 - start)) for start in range(0, 10_000, 2048)]

    def fill(grid):
        grid.show_schema(batches[0].schema)
        for item in batches:
            grid.add_batch(item)

    async def check(grid, pilot):
        assert grid.row_count == 10_000
        columns = 2
        sampled = WIDTH_SAMPLE_ROWS * columns
        assert grid.size.height == 21
        visible = 20 * columns
        assert grid.converted_cells <= sampled + visible
        grid.scroll_to(y=5_000, animate=False)
        await pilot.pause()
        assert line(grid, 1).split()[0] == "5000"
        assert grid.converted_cells <= sampled + 2 * visible

    run_pilot(fill, check)


def test_a_message_replaces_the_result():
    data = batch(0, 3)

    def fill(grid):
        grid.show_schema(data.schema)
        grid.add_batch(data)
        grid.show_message("LBJ-client-parser: line 1\n  RETURN\n  ^")

    async def check(grid, pilot):
        assert [line(grid, y).rstrip() for y in range(3)] == ["LBJ-client-parser: line 1", "  RETURN", "  ^"]
        assert grid.row_count == 0

    run_pilot(fill, check)
