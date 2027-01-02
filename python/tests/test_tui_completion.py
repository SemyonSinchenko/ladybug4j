"""Completion: offsets and locations, the debounced request, stale answers, the menu, and insertion."""

from __future__ import annotations

import threading

import pytest

import ladybug4j
from _pilot import editor, run_app, wait_until
from conftest import BENCHMARK_DB
from ladybug4j.tui import app as tui_app
from ladybug4j.tui import keys
from ladybug4j.tui.app import TuiApp
from ladybug4j.tui.completion import CompletionMenu, location_of, offset_of, triggers_completion
from ladybug4j.tui.help import HelpLine


@pytest.mark.parametrize(
    ("lines", "location", "offset"),
    [
        (["RETURN 1;", "MATCH (n) RET"], (1, 13), 23),
        (["RETURN 1;", "MATCH (n) RET"], (0, 0), 0),
        (["RETURN 1;", ""], (1, 0), 10),
        (["RETURN 'ü日';", "RET"], (1, 3), 16),
        ([""], (0, 0), 0),
    ],
)
def test_offsets_and_locations_are_inverse(lines, location, offset):
    assert offset_of(lines, location) == offset
    assert location_of(lines, offset) == location
    assert len("\n".join(lines)[:offset]) == offset


def test_an_offset_past_the_end_is_the_end():
    assert location_of(["ab", "c"], 99) == (1, 1)


@pytest.mark.parametrize(
    ("text", "triggers"),
    [("MATCH (n:P", True), ("MATCH (n:", True), ("n.", True), ("x_", True), ("RETURN 1", True), ("MATCH (", False), ("RETURN ", False), ("", False)],
)
def test_what_triggers_a_request(text, triggers):
    assert triggers_completion(text, len(text)) is triggers


@pytest.fixture
def app(jvm, tmp_path):
    return TuiApp(ladybug4j.Database(BENCHMARK_DB), state_dir=tmp_path)


def menu(app) -> CompletionMenu:
    return app.query_one(CompletionMenu)


def listed(app) -> list[tuple[str, str]]:
    return [(candidate.text, candidate.kind) for candidate in menu(app).candidates]


async def type_text(pilot, text: str) -> None:
    await pilot.press(*[{" ": "space", "(": "left_parenthesis", ":": "colon", ".": "full_stop"}.get(c, c) for c in text])


async def open_menu(app, pilot, text: str) -> None:
    await type_text(pilot, text)
    await wait_until(pilot, lambda: menu(app).is_open, message=f"for the menu of {text!r}")


def test_label_candidates_appear_after_a_pause(app):
    async def scenario(app, pilot):
        await open_menu(app, pilot, "MATCH (n:Per")
        assert ("Person", "LABEL") in listed(app)
        assert app.focused is editor(app)
        assert app.completion_requests == 1
        assert "label" in str(menu(app).get_option_at_index(0).prompt)

    run_app(app, scenario)


def test_the_statement_at_the_cursor_of_a_multi_statement_buffer(app):
    async def scenario(app, pilot):
        editor(app).load_programmatically("RETURN 1;\n")
        editor(app).move_cursor((1, 0))
        await open_menu(app, pilot, "MATCH (n) RET")
        assert ("RETURN", "KEYWORD") in listed(app)

    run_app(app, scenario)


def test_no_candidates_keep_the_menu_closed(app):
    async def scenario(app, pilot):
        await type_text(pilot, "MATCH (n:Zzz")
        await wait_until(pilot, lambda: app.completion_requests == 1)
        await wait_until(pilot, lambda: all(w.is_finished for w in app.workers if w.group == "completion"))
        await pilot.pause(0.1)
        assert not menu(app).is_open
        assert app.focused is editor(app)

    run_app(app, scenario)


def test_fast_typing_issues_one_request_for_the_last_text(app, monkeypatch):
    # Typing is fast when every key arrives within the pause; a loaded host can space the pilot's
    # keys by more than the default pause, so the pause here is long enough for any key gap.
    monkeypatch.setattr(tui_app, "COMPLETION_PAUSE_SECONDS", 1.0)
    requests = []
    real_completions = app._database.completions

    def recording(text, cursor):
        requests.append((text, cursor))
        return real_completions(text, cursor)

    app._database.completions = recording

    async def scenario(app, pilot):
        await type_text(pilot, "MATCH (n:Per")
        await wait_until(pilot, lambda: menu(app).is_open)
        await pilot.pause(0.3)
        assert app.completion_requests == 1
        assert requests == [("MATCH (n:Per", 12)]

    run_app(app, scenario)


def test_candidates_for_changed_text_are_dropped(app):
    release = threading.Event()
    entered = threading.Event()
    real_completions = app._database.completions

    def held(text, cursor):
        entered.set()
        assert release.wait(30)
        return real_completions(text, cursor)

    app._database.completions = held

    async def scenario(app, pilot):
        await type_text(pilot, "MATCH (n:Per")
        await wait_until(pilot, entered.is_set)
        # A space does not request completions, so the held request is the only one.
        await pilot.press("space")
        release.set()
        await wait_until(pilot, lambda: all(w.is_finished for w in app.workers if w.group == "completion"))
        await pilot.pause(0.1)
        assert not menu(app).is_open
        assert editor(app).text == "MATCH (n:Per "

    run_app(app, scenario)


def test_the_help_line_follows_the_menu(app):
    async def scenario(app, pilot):
        await open_menu(app, pilot, "MATCH (n:Per")
        line = app.query_one(HelpLine).text
        assert line.startswith("Up: up | Down: down | Insert: tab | Close: esc | ")
        assert app.focus_region() == keys.COMPLETION
        await pilot.press("escape")
        assert not menu(app).is_open
        assert app.query_one(HelpLine).text.startswith("Run: ctrl+r | ")

    run_app(app, scenario)


@pytest.mark.parametrize("key", ["tab", "enter"])
def test_insert_a_label(app, key):
    async def scenario(app, pilot):
        await open_menu(app, pilot, "MATCH (n:Per")
        assert listed(app)[0] == ("Person", "LABEL")
        await pilot.press(key)
        assert editor(app).text == "MATCH (n:Person"
        assert editor(app).cursor_location == (0, 15)
        assert not menu(app).is_open
        # The insertion does not request completions again.
        await pilot.pause(0.3)
        assert app.completion_requests == 1 and not menu(app).is_open

    run_app(app, scenario)


def test_insert_in_the_middle_of_a_buffer(app):
    async def scenario(app, pilot):
        editor(app).load_programmatically("MATCH (n) \nRETURN 2;")
        editor(app).move_cursor((0, 10))
        await open_menu(app, pilot, "RET")
        index = listed(app).index(("RETURN", "KEYWORD"))
        for _ in range(index):
            await pilot.press("down")
        await pilot.press("tab")
        assert editor(app).document.lines == ["MATCH (n) RETURN", "RETURN 2;"]

    run_app(app, scenario)


@pytest.mark.parametrize("down", ["down", "ctrl+n"])
def test_select_another_candidate(app, down):
    async def scenario(app, pilot):
        await open_menu(app, pilot, "MATCH (n:Person) RETURN n.")
        candidates = listed(app)
        assert len(candidates) > 1
        await pilot.press(down, "enter")
        assert editor(app).text == "MATCH (n:Person) RETURN n." + candidates[1][0]
        assert "\n" not in editor(app).text

    run_app(app, scenario)


def test_up_first_and_last_move_in_the_menu(app):
    async def scenario(app, pilot):
        await open_menu(app, pilot, "MATCH (n:Person) RETURN n.")
        count = len(listed(app))
        await pilot.press("alt+greater_than_sign")
        assert menu(app).highlighted == count - 1
        await pilot.press("ctrl+p", "up")
        assert menu(app).highlighted == count - 3
        await pilot.press("alt+less_than_sign")
        assert menu(app).highlighted == 0
        assert editor(app).text == "MATCH (n:Person) RETURN n."

    run_app(app, scenario)


@pytest.mark.parametrize("key", ["escape", "ctrl+g"])
def test_escape_and_ctrl_g_close_the_menu(app, key):
    async def scenario(app, pilot):
        await open_menu(app, pilot, "MATCH (n:Per")
        await pilot.press(key)
        assert not menu(app).is_open
        assert editor(app).text == "MATCH (n:Per"
        assert app.focused is editor(app) and not app.running

    run_app(app, scenario)


def test_ctrl_space_requests_at_once(app):
    async def scenario(app, pilot):
        editor(app).load_programmatically("MATCH (n) RETURN ")
        editor(app).move_cursor(editor(app).document.end)
        await pilot.pause(0.3)
        assert app.completion_requests == 0
        await pilot.press("ctrl+space")
        await wait_until(pilot, lambda: menu(app).is_open)
        assert app.completion_requests == 1

    run_app(app, scenario)


def test_keys_edit_normally_with_the_menu_closed(app):
    async def scenario(app, pilot):
        await type_text(pilot, "RETURN 1")
        await pilot.press("escape")
        assert not menu(app).is_open
        await pilot.press("enter", "tab", "x", "up", "end")
        assert editor(app).document.lines == ["RETURN 1", "    x"]
        assert editor(app).cursor_location == (0, 8)

    run_app(app, scenario)
