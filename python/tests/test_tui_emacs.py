"""Readline-style keys: editor movement, kill and yank, history recall, and navigation elsewhere."""

from __future__ import annotations

import asyncio

import pytest
from textual._xterm_parser import XTermParser
from textual.app import App, ComposeResult

import ladybug4j
from _pilot import editor, grid, run_app, run_statement, wait_until
from conftest import BENCHMARK_DB, BULK_DB
from ladybug4j.tui.app import TuiApp
from ladybug4j.tui.editor import CypherEditor


class EditorApp(App):
    def __init__(self, text: str, cursor: tuple[int, int]) -> None:
        super().__init__()
        self.text, self.cursor = text, cursor

    def compose(self) -> ComposeResult:
        yield CypherEditor(self.text)

    def on_mount(self) -> None:
        self.query_one(CypherEditor).move_cursor(self.cursor)


def press(text: str, cursor: tuple[int, int], *keys: str) -> CypherEditor:
    """The editor after ``keys`` on ``text`` with the cursor at ``cursor``."""
    found = []

    async def scenario():
        app = EditorApp(text, cursor)
        async with app.run_test() as pilot:
            await pilot.pause()
            await pilot.press(*keys)
            found.append(app.query_one(CypherEditor))

    asyncio.run(asyncio.wait_for(scenario(), timeout=60))
    return found[0]


def test_character_and_word_movement_match_their_counterparts():
    emacs = press("MATCH (person)", (0, 0), "alt+f", "ctrl+f", "ctrl+f").cursor_location
    assert emacs == press("MATCH (person)", (0, 0), "ctrl+right", "right", "right").cursor_location == (0, 7)
    assert press("MATCH (person)", (0, 7), "alt+b", "ctrl+b").cursor_location == press(
        "MATCH (person)", (0, 7), "ctrl+left", "left"
    ).cursor_location


def test_line_and_buffer_ends():
    text = "MATCH (n)\nWHERE n.x = 1\nRETURN n"
    locations = []

    async def scenario():
        app = EditorApp(text, (1, 3))
        async with app.run_test() as pilot:
            await pilot.pause()
            for key in ("ctrl+e", "alt+greater_than_sign", "alt+less_than_sign", "ctrl+end", "ctrl+home"):
                await pilot.press(key)
                locations.append(app.query_one(CypherEditor).cursor_location)

    asyncio.run(asyncio.wait_for(scenario(), timeout=60))
    assert locations == [(1, 13), (2, 8), (0, 0), (2, 8), (0, 0)]


def test_kill_and_yank():
    assert press("RETURN 1 AS x", (0, 8), "ctrl+k", "ctrl+a", "ctrl+y").text == " AS xRETURN 1"


def test_consecutive_kills_join():
    assert press("RETURN a b", (0, 10), "ctrl+w", "ctrl+w").text == "RETURN "
    assert press("RETURN a b", (0, 10), "ctrl+w", "ctrl+w", "ctrl+y").text == "RETURN a b"
    assert press("RETURN a b", (0, 0), "alt+d", "alt+d", "ctrl+e", "ctrl+y").text == " bRETURN a"


def test_a_movement_between_kills_starts_a_new_kill():
    assert press("RETURN a b", (0, 10), "ctrl+w", "left", "right", "ctrl+w", "ctrl+e", "ctrl+y").text == "RETURN a "


def test_kills_to_the_line_start_and_across_a_line_break():
    assert press("RETURN 1\nAS x", (1, 2), "ctrl+u", "ctrl+e", "ctrl+y").text == "RETURN 1\n xAS"
    assert press("RETURN 1\nAS x", (0, 8), "ctrl+k", "ctrl+k", "ctrl+y").text == "RETURN 1\nAS x"


def test_transpose():
    editor = press("RETRUN", (0, 4), "ctrl+t")
    assert editor.text == "RETURN" and editor.cursor_location == (0, 5)
    assert press("RETURN 1;ab", (0, 11), "ctrl+t").text == "RETURN 1;ba"
    assert press("x", (0, 1), "ctrl+t").text == "x"


def test_delete_undo_and_redo():
    assert press("RETURN", (0, 6), "ctrl+h").text == "RETUR"
    assert press("RETURN", (0, 0), "ctrl+d").text == "ETURN"
    assert press("RETURN", (0, 6), "ctrl+h", "ctrl+underscore").text == "RETURN"
    assert press("RETURN", (0, 6), "ctrl+h", "ctrl+z", "ctrl+shift+z").text == "RETUR"


@pytest.mark.parametrize(("sequence", "key"), [("\x1bf", "ctrl+right"), ("\x1bb", "ctrl+left"), ("\x1b[102;3u", "alt+f"), ("\x1b[60;3u", "alt+less_than_sign")])
def test_an_escape_prefixed_alt_key_is_one_key_and_no_escape(sequence, key):
    parser = XTermParser()
    pressed = [event.key for event in [*parser.feed(sequence), *parser.feed("")] if hasattr(event, "key")]
    assert pressed == [key]


@pytest.fixture
def app(jvm, tmp_path):
    return TuiApp(ladybug4j.Database(BENCHMARK_DB), state_dir=tmp_path)


@pytest.mark.parametrize("key", ["up", "ctrl+p", "alt+p"])
def test_recall_the_previous_statement(app, key):
    async def scenario(app, pilot):
        await run_statement(app, pilot, "RETURN 1")
        await run_statement(app, pilot, "RETURN 2")
        await pilot.press(key, key)
        assert editor(app).text == "RETURN 1"
        assert editor(app).cursor_location == editor(app).document.end

    run_app(app, scenario)


def test_up_moves_within_a_multi_line_buffer_first(app):
    async def scenario(app, pilot):
        await run_statement(app, pilot, "RETURN 1")
        editor(app).load_programmatically("MATCH (n)\nWHERE n.x = 1\nRETURN n")
        editor(app).move_cursor((2, 3))
        await pilot.press("ctrl+p")
        assert editor(app).cursor_location[0] == 1 and editor(app).text.startswith("MATCH (n)\n")
        await pilot.press("ctrl+p")
        assert editor(app).cursor_location[0] == 0 and editor(app).text.startswith("MATCH (n)\n")
        await pilot.press("ctrl+p")
        assert editor(app).text == "RETURN 1"

    run_app(app, scenario)


def test_down_on_the_last_line_moves_forward_and_restores_the_unsaved_buffer(app):
    async def scenario(app, pilot):
        await run_statement(app, pilot, "RETURN 1")
        await run_statement(app, pilot, "RETURN 2")
        editor(app).load_programmatically("MATCH (n)")
        await pilot.press("alt+p")
        assert editor(app).text == "RETURN 2"
        await pilot.press("alt+n")
        assert editor(app).text == "MATCH (n)"
        await pilot.press("up", "up", "down")
        assert editor(app).text == "RETURN 2"
        await pilot.press("ctrl+n")
        assert editor(app).text == "MATCH (n)"

    run_app(app, scenario)


def test_the_results_grid_pages_and_jumps(jvm, tmp_path):
    app = TuiApp(ladybug4j.Database(BULK_DB), max_rows=10_000, state_dir=tmp_path)

    async def scenario(app, pilot):
        await run_statement(app, pilot, "MATCH (b:bulk) RETURN b.id")
        assert grid(app).row_count == 10_000
        grid(app).focus()
        await pilot.press("ctrl+v")
        page = grid(app).scrollable_content_region.height
        await wait_until(pilot, lambda: grid(app).scroll_y == page)
        await pilot.press("alt+greater_than_sign")
        await wait_until(pilot, lambda: grid(app).scroll_y == grid(app).max_scroll_y)
        assert grid(app).max_scroll_y > 9_000
        await pilot.press("alt+v")
        await wait_until(pilot, lambda: grid(app).scroll_y == grid(app).max_scroll_y - page)
        await pilot.press("alt+less_than_sign")
        await wait_until(pilot, lambda: grid(app).scroll_y == 0)
        await pilot.press("ctrl+n", "ctrl+n", "ctrl+p")
        await wait_until(pilot, lambda: grid(app).scroll_y == 1)

    run_app(app, scenario)
