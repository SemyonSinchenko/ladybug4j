"""The key table against the declared bindings, the help line, the key map, and focus regions."""

from __future__ import annotations

import pytest
from textual.screen import Screen
from textual.widgets import TabbedContent

import ladybug4j
from _blocking import BlockedDatabase
from _pilot import editor, grid, run_app, run_statement, state, wait_until
from conftest import BENCHMARK_DB, BULK_DB
from ladybug4j.tui import keys
from ladybug4j.tui.app import TuiApp
from ladybug4j.tui.editor import CypherEditor
from ladybug4j.tui.grid import ResultGrid
from ladybug4j.tui.help import HelpLine, KeyMapList, KeyMapScreen, help_line
from ladybug4j.tui.panes import ExplainPane, MemoryPane, Pane, ProfilePane
from ladybug4j.tui.schema import SchemaTree
from ladybug4j.tui.status import RUNNING

# The classes that declare bindings, by the key table regions their bindings belong to.
DECLARING = [
    (TuiApp, (keys.GLOBAL, keys.COMPLETION)),
    (Screen, (keys.GLOBAL,)),
    (CypherEditor, (keys.EDITOR,)),
    (ResultGrid, (keys.RESULTS,)),
    (SchemaTree, (keys.SCHEMA,)),
    (Pane, (keys.PANE,)),
    (ExplainPane, (keys.PANE,)),
    (ProfilePane, (keys.PANE,)),
    (MemoryPane, (keys.PANE,)),
    (KeyMapScreen, (keys.KEY_MAP,)),
    (KeyMapList, (keys.KEY_MAP,)),
]
# Keys of priority app bindings, which act before any widget's binding of the same key.
PRIORITY = {key for row in keys.rows(keys.GLOBAL) if row.priority for key in row.keys}
GLOBAL_ACTIONS = {row.action for row in keys.rows(keys.GLOBAL) if row.action}


def declared(cls) -> dict[str, set[str]]:
    return {key: {binding.action for binding in bindings} for key, bindings in cls._merge_bindings().key_to_bindings.items()}


@pytest.mark.parametrize(("cls", "regions"), DECLARING, ids=lambda value: getattr(value, "__name__", None))
def test_every_declared_binding_is_in_the_table(cls, regions):
    listed = {key for region in regions for row in keys.rows(region) for key in row.keys}
    missing = [key for key in declared(cls) if key not in listed and not (cls is CypherEditor and key in PRIORITY)]
    assert missing == []


@pytest.mark.parametrize("region", [keys.GLOBAL, keys.COMPLETION, keys.EDITOR, keys.RESULTS, keys.SCHEMA, keys.PANE, keys.KEY_MAP])
def test_every_row_with_an_action_is_bound(region):
    bound: dict[str, set[str]] = {}
    for cls, regions in DECLARING:
        if region in regions:
            for key, actions in declared(cls).items():
                bound.setdefault(key, set()).update(actions)
    unbound = [(key, row.action) for row in keys.rows(region) if row.action for key in row.keys if row.action not in bound.get(key, set())]
    assert unbound == []


def test_alternatives_share_a_row():
    [down] = [row for row in keys.rows(keys.RESULTS) if row.action == "scroll_down"]
    assert down.keys == ("down", "ctrl+n")


@pytest.mark.parametrize(("key", "shown"), [("alt+less_than_sign", "alt+<"), ("ctrl+underscore", "ctrl+_"), ("escape", "esc"), ("question_mark", "?"), ("ctrl+r", "ctrl+r")])
def test_key_names_are_displayed_as_typed(key, shown):
    assert keys.display(key) == shown


ENTRIES = [("Run", "ctrl+r"), ("Cancel", "esc"), ("Explain", "f3"), ("Quit", "ctrl+q"), ("Keybindings", "f1")]


def test_the_help_line_keeps_the_order_and_ends_with_the_key_map():
    assert help_line(ENTRIES, 200).plain == "Run: ctrl+r | Cancel: esc | Explain: f3 | Quit: ctrl+q | Keybindings: f1"


def test_a_narrow_help_line_drops_entries_from_the_end_and_keeps_the_key_map():
    assert help_line(ENTRIES, 43).plain == "Run: ctrl+r | Cancel: esc | Keybindings: f1"
    assert help_line(ENTRIES, 42).plain == "Run: ctrl+r | Keybindings: f1"
    assert help_line(ENTRIES, 5).plain == "Keybindings: f1"


def test_the_editor_help_line_at_60_columns():
    line = help_line(keys.help_entries(keys.EDITOR), 60).plain
    assert len(line) <= 60 and line.startswith("Run: ctrl+r | Cancel: esc | ") and line.endswith(" | Keybindings: f1")


@pytest.mark.parametrize(("region", "last"), [(keys.EDITOR, "f1"), (keys.COMPLETION, "f1"), (keys.RESULTS, "?"), (keys.SCHEMA, "?"), (keys.PANE, "?")])
def test_the_key_map_entry_is_f1_where_question_mark_is_typed(region, last):
    assert keys.help_entries(region)[-1] == ("Keybindings", last)


@pytest.fixture
def app(jvm, tmp_path):
    return TuiApp(ladybug4j.Database(BENCHMARK_DB), state_dir=tmp_path)


def active_tab(app) -> str:
    return app.query_one(TabbedContent).active


def help_text(app) -> str:
    return app.query_one(HelpLine).text


def test_the_next_tab_key_cycles_the_tabs(app):
    async def scenario(app, pilot):
        editor(app).load_programmatically("RETURN 1")
        seen = []
        for _ in range(4):
            await pilot.press("f7")
            seen.append(active_tab(app))
        assert seen == ["tab-explain", "tab-profile", "tab-memory", "tab-results"]
        assert app.focused is editor(app) and editor(app).text == "RETURN 1"

    run_app(app, scenario)


def test_running_a_query_activates_the_results(app):
    async def scenario(app, pilot):
        await pilot.press("f7", "f7")
        await run_statement(app, pilot, "RETURN 1 AS one")
        assert active_tab(app) == "tab-results" and grid(app).row_count == 1

    run_app(app, scenario)


def test_focus_cycles_through_the_regions(app):
    async def scenario(app, pilot):
        editor(app).load_programmatically("RETURN 1")
        await pilot.press("f2")
        assert app.focused is app.query_one(SchemaTree)
        editor(app).focus()
        order = []
        for _ in range(3):
            await pilot.press("f6")
            order.append(type(app.focused).__name__)
        assert order == ["SchemaTree", "ResultGrid", "CypherEditor"]
        await pilot.press("shift+f6")
        assert app.focused is grid(app)
        assert editor(app).text == "RETURN 1"

    run_app(app, scenario)


def test_a_hidden_schema_browser_is_skipped(app):
    async def scenario(app, pilot):
        await pilot.press("f7")
        await pilot.press("f6")
        assert app.focused is app.query_one(ExplainPane)
        await pilot.press("f6")
        assert app.focused is editor(app)

    run_app(app, scenario)


def test_the_help_line_follows_focus(app):
    async def scenario(app, pilot):
        assert "Run: ctrl+r" in help_text(app) and "Cancel: esc" in help_text(app)
        await pilot.press("f2")
        assert "Expand: space" in help_text(app) and "Insert name: enter" in help_text(app)
        assert help_text(app).endswith("Keybindings: ?")
        await pilot.press("f6")
        assert app.focused is grid(app)
        assert "Page down: pgdn" in help_text(app)

    run_app(app, scenario)


def test_the_help_line_fits_a_narrow_terminal(app):
    async def scenario(app, pilot):
        line = help_text(app)
        assert app.query_one(HelpLine).size.height == 1
        assert len(line) <= 60 - 2 and line.endswith(" | Keybindings: f1")
        assert line.startswith("Run: ctrl+r | ")

    run_app(app, scenario, size=(60, 30))


def key_map(app) -> KeyMapScreen:
    assert isinstance(app.screen, KeyMapScreen)
    return app.screen


def test_the_key_map_from_the_results(app):
    async def scenario(app, pilot):
        grid(app).focus()
        await pilot.press("question_mark")
        text = key_map(app).text.plain
        results, everywhere = text.split("\nEverywhere\n")
        assert results.startswith("Results\n")
        assert "Page down" in results and "Up" in results
        assert "ctrl+r, f5" in everywhere and "Run" in everywhere and "Cancel" in everywhere and "Quit" in everywhere
        [down] = [line for line in results.splitlines() if line.rstrip().endswith(" Down")]
        assert "down, ctrl+n" in down
        await pilot.press("q")
        assert not isinstance(app.screen, KeyMapScreen)
        assert app.focused is grid(app)

    run_app(app, scenario)


def test_a_question_mark_in_the_editor_is_text(app):
    async def scenario(app, pilot):
        await pilot.press("question_mark")
        assert editor(app).text == "?"
        assert not isinstance(app.screen, KeyMapScreen)
        await pilot.press("f1")
        assert key_map(app).text.plain.startswith("Editor\n")
        await pilot.press("f1")
        assert not isinstance(app.screen, KeyMapScreen) and app.focused is editor(app)

    run_app(app, scenario)


def test_closing_the_key_map_while_a_query_runs_leaves_it_running(jvm, tmp_path):
    blocked = BlockedDatabase(BULK_DB, memory_wait_seconds=20)
    try:
        blocked.fill()
        app = TuiApp(blocked.database, max_rows=10_000, state_dir=tmp_path)

        async def scenario(app, pilot):
            editor(app).load_programmatically("MATCH (b:bulk) RETURN b.id")
            await pilot.press("ctrl+r")
            await wait_until(pilot, lambda: state(app) == RUNNING)
            await pilot.press("f1")
            key_map(app)
            for key in ("f6", "f7", "ctrl+c", "f2"):
                await pilot.press(key)
                assert isinstance(app.screen, KeyMapScreen), key
            await pilot.press("escape")
            assert not isinstance(app.screen, KeyMapScreen)
            await pilot.pause(0.2)
            assert state(app) == RUNNING and app.running
            assert app.focused is editor(app) and active_tab(app) == "tab-results"
            blocked.release()
            await wait_until(pilot, lambda: not app.running)

        run_app(app, scenario)
    finally:
        blocked.close()


def test_every_key_that_can_act_is_in_the_key_map(app):
    async def scenario(app, pilot):
        await pilot.press("f2")
        regions = [editor(app), app.query_one(SchemaTree), grid(app), app.query_one(ExplainPane), app.query_one(ProfilePane), app.query_one(MemoryPane)]
        for widget in regions:
            widget.focus()
            await pilot.pause()
            # The completion menu's priority keys act only while the menu is open in the editor.
            can_act = {
                key
                for node, bindings in app.screen._binding_chain
                for key, key_bindings in bindings.key_to_bindings.items()
                if widget is editor(app) or node is not app or any(b.action in GLOBAL_ACTIONS for b in key_bindings)
            }
            await pilot.press("f1")
            missing = can_act - key_map(app).listed_keys
            assert missing == set(), type(widget).__name__
            assert all(line.strip() for line in key_map(app).text.plain.splitlines() if line.startswith("  "))
            await pilot.press("escape")

    run_app(app, scenario)
