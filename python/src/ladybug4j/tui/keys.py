"""The one key table of the TUI: bindings, help line entries, and the key map come from it.

Each row names Textual key names (the first one is shown in the help line), the action, a
people-facing description, the region where the keys act, the row's place in the help line
(``None`` when it is listed only in the key map), and whether the binding has priority. A
row without an action names keys a Textual widget already binds the same way; it is listed,
never bound. A test checks that every binding the TUI declares is in the table and every row
with an action is bound.

Key names were checked against Textual 8.2.8: ``ctrl+_`` is ``ctrl+underscore`` and
``Alt+<`` is ``alt+less_than_sign``. In a terminal without the kitty keyboard protocol,
``Alt+F``/``Alt+B`` arrive as ``ctrl+right``/``ctrl+left`` and ``Ctrl+H`` as ``backspace``,
which are bound the same way; ``Alt+<``, ``Alt+>``, ``Ctrl+Shift+Z``, and ``Shift+F6`` are
reported only with that protocol.
"""

from __future__ import annotations

from dataclasses import dataclass

from textual.binding import Binding

EDITOR = "editor"
COMPLETION = "completion"
RESULTS = "results"
SCHEMA = "schema"
PANE = "pane"
KEY_MAP = "key map"
GLOBAL = "global"

REGION_TITLES = {
    EDITOR: "Editor",
    COMPLETION: "Completion menu",
    RESULTS: "Results",
    SCHEMA: "Schema",
    PANE: "Explain, Profile, and Memory",
    KEY_MAP: "Key map",
    GLOBAL: "Everywhere",
}


@dataclass(frozen=True)
class Key:
    keys: tuple[str, ...]
    action: str | None
    description: str
    region: str
    help_rank: int | None = None
    priority: bool = False


def _scrolling(region: str) -> tuple[Key, ...]:
    """The scroll keys of the results grid and the panes."""
    return (
        Key(("up", "ctrl+p"), "scroll_up", "Up", region),
        Key(("down", "ctrl+n"), "scroll_down", "Down", region),
        Key(("left", "ctrl+b"), "scroll_left", "Left", region),
        Key(("right", "ctrl+f"), "scroll_right", "Right", region),
        Key(("pagedown", "ctrl+v"), "page_down", "Page down", region, 31),
        Key(("pageup", "alt+v"), "page_up", "Page up", region, 32),
        Key(("home", "alt+less_than_sign"), "scroll_home", "Top", region),
        Key(("end", "alt+greater_than_sign"), "scroll_end", "Bottom", region),
        Key(("ctrl+pageup",), None, "Page left", region),
        Key(("ctrl+pagedown",), None, "Page right", region),
        Key(("question_mark",), "app.key_map", "Keybindings", region),
    )


KEYS: tuple[Key, ...] = (
    # Bound on the app; Esc, Ctrl+C, Ctrl+Q, F6, and F7 have priority over the focused widget
    # (TextArea binds F6 and F7 to selections).
    Key(("ctrl+r", "f5"), "run", "Run", GLOBAL, 10),
    Key(("escape",), "cancel", "Cancel", GLOBAL, 20, priority=True),
    Key(("ctrl+c",), "cancel_or_copy", "Cancel, or copy in the editor", GLOBAL, priority=True),
    Key(("f3",), "explain", "Explain", GLOBAL, 40),
    Key(("f4",), "explain_codegen", "Codegen report", GLOBAL),
    Key(("f2",), "toggle_schema", "Schema", GLOBAL, 50),
    Key(("f7",), "next_tab", "Next tab", GLOBAL, 60, priority=True),
    Key(("f8",), "close_result", "Close result", GLOBAL),
    Key(("f6",), "focus_next_region", "Focus", GLOBAL, 70, priority=True),
    Key(("shift+f6",), "focus_previous_region", "Focus back", GLOBAL, priority=True),
    Key(("f1",), "key_map", "Keybindings", GLOBAL),
    Key(("ctrl+q",), "quit", "Quit", GLOBAL, 80, priority=True),
    Key(("tab",), None, "Next widget, outside the editor", GLOBAL),
    Key(("shift+tab",), None, "Previous widget", GLOBAL),
    Key(("super+c",), None, "Copy", GLOBAL),
    # Bound on the app with priority while the menu is open; the actions skip when it is closed.
    Key(("up", "ctrl+p"), "completion_previous", "Up", COMPLETION, 1, priority=True),
    Key(("down", "ctrl+n"), "completion_next", "Down", COMPLETION, 2, priority=True),
    Key(("tab", "enter"), "completion_insert", "Insert", COMPLETION, 3, priority=True),
    Key(("escape", "ctrl+g"), None, "Close", COMPLETION, 4),
    Key(("alt+less_than_sign",), "completion_first", "First", COMPLETION, priority=True),
    Key(("alt+greater_than_sign",), "completion_last", "Last", COMPLETION, priority=True),
    # Bound on CypherEditor.
    Key(("ctrl+space", "ctrl+@"), "app.complete", "Complete", EDITOR, 30),
    Key(("ctrl+g",), "app.cancel", "Cancel, or close the completion menu", EDITOR),
    Key(("up", "ctrl+p"), "cursor_up_or_history", "Up; on the first line, previous statement", EDITOR),
    Key(("down", "ctrl+n"), "cursor_down_or_history", "Down; on the last line, next statement", EDITOR),
    Key(("alt+p",), "app.history_previous", "Previous statement", EDITOR),
    Key(("alt+n",), "app.history_next", "Next statement", EDITOR),
    Key(("left", "ctrl+b"), "cursor_left", "Left", EDITOR),
    Key(("right", "ctrl+f"), "cursor_right", "Right", EDITOR),
    Key(("ctrl+left", "alt+b"), "cursor_word_left", "Word left", EDITOR),
    Key(("ctrl+right", "alt+f"), "cursor_word_right", "Word right", EDITOR),
    Key(("home", "ctrl+a"), None, "Line start", EDITOR),
    Key(("end", "ctrl+e"), None, "Line end", EDITOR),
    Key(("ctrl+home", "alt+less_than_sign"), "cursor_document_start", "Buffer start", EDITOR),
    Key(("ctrl+end", "alt+greater_than_sign"), "cursor_document_end", "Buffer end", EDITOR),
    Key(("pageup",), None, "Page up", EDITOR),
    Key(("pagedown",), None, "Page down", EDITOR),
    Key(("ctrl+pageup",), None, "Page left", EDITOR),
    Key(("ctrl+pagedown",), None, "Page right", EDITOR),
    Key(("shift+left", "shift+right", "shift+up", "shift+down"), None, "Select", EDITOR),
    Key(("ctrl+shift+left", "ctrl+shift+right"), None, "Select by word", EDITOR),
    Key(("shift+home", "shift+end"), None, "Select to line start or end", EDITOR),
    Key(("backspace", "ctrl+h"), "delete_left", "Delete left", EDITOR),
    Key(("delete", "ctrl+d"), None, "Delete right", EDITOR),
    Key(("ctrl+w", "alt+backspace", "ctrl+backspace"), None, "Kill word left", EDITOR),
    Key(("alt+d", "alt+delete"), "delete_word_right", "Kill word right", EDITOR),
    Key(("ctrl+k",), "kill_to_end_of_line", "Kill to line end", EDITOR),
    Key(("ctrl+u", "super+backspace"), None, "Kill to line start", EDITOR),
    Key(("ctrl+y",), "yank", "Insert the killed text", EDITOR),
    Key(("ctrl+t",), "transpose", "Swap characters", EDITOR),
    Key(("ctrl+shift+k",), None, "Delete line", EDITOR),
    Key(("ctrl+z", "ctrl+underscore", "super+z"), "undo", "Undo", EDITOR),
    Key(("ctrl+shift+z", "super+y"), "redo", "Redo", EDITOR),
    Key(("ctrl+x", "super+x"), None, "Cut", EDITOR),
    Key(("ctrl+c", "super+c"), None, "Copy", EDITOR),
    Key(("ctrl+v",), None, "Paste", EDITOR),
    # Bound on ResultGrid, the panes, and SchemaTree.
    *_scrolling(RESULTS),
    *_scrolling(PANE),
    Key(("up", "ctrl+p"), "cursor_up", "Up", SCHEMA),
    Key(("down", "ctrl+n"), "cursor_down", "Down", SCHEMA),
    Key(("space",), None, "Expand", SCHEMA, 31),
    Key(("enter",), None, "Insert name", SCHEMA, 32),
    Key(("shift+space",), None, "Expand or collapse all", SCHEMA),
    Key(("home", "alt+less_than_sign"), "scroll_home", "Top", SCHEMA),
    Key(("end", "alt+greater_than_sign"), "scroll_end", "Bottom", SCHEMA),
    Key(("pageup",), None, "Page up", SCHEMA),
    Key(("pagedown",), None, "Page down", SCHEMA),
    Key(("left",), None, "Scroll left", SCHEMA),
    Key(("right",), None, "Scroll right", SCHEMA),
    Key(("ctrl+pageup",), None, "Page left", SCHEMA),
    Key(("ctrl+pagedown",), None, "Page right", SCHEMA),
    Key(("shift+left",), None, "Parent", SCHEMA),
    Key(("shift+right",), None, "Next sibling of the parent", SCHEMA),
    Key(("shift+up",), None, "Previous sibling", SCHEMA),
    Key(("shift+down",), None, "Next sibling", SCHEMA),
    Key(("question_mark",), "app.key_map", "Keybindings", SCHEMA),
    # Bound on KeyMapScreen (close) and its list (scrolling).
    Key(("escape", "q", "question_mark", "f1"), "close", "Close", KEY_MAP),
    Key(("up", "ctrl+p"), "scroll_up", "Up", KEY_MAP),
    Key(("down", "ctrl+n"), "scroll_down", "Down", KEY_MAP),
    Key(("home", "alt+less_than_sign"), "scroll_home", "Top", KEY_MAP),
    Key(("end", "alt+greater_than_sign"), "scroll_end", "Bottom", KEY_MAP),
    Key(("pageup",), None, "Page up", KEY_MAP),
    Key(("pagedown",), None, "Page down", KEY_MAP),
    Key(("left",), None, "Left", KEY_MAP),
    Key(("right",), None, "Right", KEY_MAP),
    Key(("ctrl+pageup",), None, "Page left", KEY_MAP),
    Key(("ctrl+pagedown",), None, "Page right", KEY_MAP),
)

# Key name parts shown as the character a person types.
_DISPLAY = {
    "less_than_sign": "<",
    "greater_than_sign": ">",
    "question_mark": "?",
    "underscore": "_",
    "escape": "esc",
    "pagedown": "pgdn",
    "pageup": "pgup",
}


def rows(region: str) -> tuple[Key, ...]:
    return tuple(row for row in KEYS if row.region == region)


def bindings(region: str, actions: set[str] | None = None) -> list[Binding]:
    """The Textual bindings of ``region``'s rows that have an action, optionally only those
    whose action is in ``actions``."""
    return [
        Binding(",".join(row.keys), row.action, row.description, show=False, priority=row.priority)
        for row in rows(region)
        if row.action is not None and (actions is None or row.action in actions)
    ]


def display(key: str) -> str:
    """A Textual key name as people read it, such as ``alt+<`` for ``alt+less_than_sign``."""
    return "+".join(_DISPLAY.get(part, part) for part in key.split("+"))


def key_map_entry(region: str) -> tuple[str, str]:
    """The help line's last entry: ``?`` where it is bound, otherwise ``f1``, which works everywhere."""
    return ("Keybindings", "?" if region in (RESULTS, SCHEMA, PANE) else "f1")


def help_entries(region: str) -> list[tuple[str, str]]:
    """``(description, key)`` of the ranked rows of ``region`` and of ``GLOBAL``, in rank
    order, then the key-map entry."""
    ranked = [row for row in KEYS if row.help_rank is not None and row.region in (region, GLOBAL)]
    ranked.sort(key=lambda row: row.help_rank)
    return [(row.description, display(row.keys[0])) for row in ranked] + [key_map_entry(region)]
