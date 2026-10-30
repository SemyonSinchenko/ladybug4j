"""The Cypher editor: a Textual ``TextArea`` highlighted by the Pygments Cypher lexer."""

from __future__ import annotations

import re

from pygments.token import Comment, Keyword, Name, Number, Operator, String
from textual import events
from textual.widgets import TextArea

from . import keys, statements
from .completion import offset_of

# Pygments token types to TextArea theme highlight names, most specific first.
_HIGHLIGHTS = (
    (Comment, "comment"),
    (String, "string"),
    (Number, "number"),
    (Keyword, "keyword"),
    (Operator, "operator"),
    (Name.Variable, "variable"),
    (Name.Label, "type"),
)


def highlight_name(token_type) -> str | None:
    for parent, name in _HIGHLIGHTS:
        if token_type in parent:
            return name
    return None


class CypherEditor(TextArea):
    """A multi-statement Cypher buffer with syntax highlighting and readline-style keys.

    Textual highlights only through tree-sitter, and there is no maintained tree-sitter Cypher
    grammar, so this overrides the private ``TextArea._build_highlight_map`` (Textual is pinned
    exactly, and ``test_tui_editor.py`` fails if the hook changes). Textual calls it after every
    edit and fills ``self._highlights[row]`` with ``(start_byte, end_byte | None, name)``
    tuples, whose columns are UTF-8 byte offsets of the row.

    Killed text (``Ctrl+K``, ``Ctrl+U``, ``Ctrl+W``, ``Alt+D``) is kept in a one-entry kill
    buffer, which ``Ctrl+Y`` inserts; consecutive kills join, as in readline. Edits made by
    the program rather than typed go through :meth:`load_programmatically` and
    :meth:`replace_programmatically`, which count them in ``programmatic_edits`` so that the
    ``Changed`` message of each can be told apart from typing.
    """

    BINDINGS = keys.bindings(keys.EDITOR)

    def __init__(self, text: str = "", **kwargs) -> None:
        super().__init__(
            text,
            language=None,
            theme="monokai",
            soft_wrap=False,
            tab_behavior="indent",
            show_line_numbers=True,
            **kwargs,
        )
        self.programmatic_edits = 0
        # While set, Tab is left to the app's completion binding instead of indenting.
        self.completion_open = False
        self.kill_buffer = ""
        # Whether the last key was a kill and where it left the cursor; a further kill there joins it.
        self._last_key_killed = False
        self._kill_continues = False
        self._kill_location: tuple[int, int] | None = None

    def check_consume_key(self, key: str, character: str | None = None) -> bool:
        # Textual drops a key that the focused widget consumes from every other binding chain,
        # priority bindings included.
        if key == "tab" and self.completion_open:
            return False
        return super().check_consume_key(key, character)

    async def _on_key(self, event: events.Key) -> None:
        # Runs before the key's binding; TextArea's own _on_key runs after this one.
        self._kill_continues = self._last_key_killed
        self._last_key_killed = False

    def load_programmatically(self, text: str) -> None:
        self.programmatic_edits += 1
        self.load_text(text)

    def replace_programmatically(self, text: str, start: tuple[int, int], end: tuple[int, int]) -> None:
        """Replaces ``start``..``end`` with ``text`` as one undo step and puts the cursor after it."""
        self.programmatic_edits += 1
        result = self.replace(text, start, end, maintain_selection_offset=False)
        self.move_cursor(result.end_location)

    def buffer_text(self) -> str:
        """The buffer with ``\\n`` line ends, which :meth:`cursor_offset` counts in."""
        return "\n".join(self.document.lines)

    def cursor_offset(self) -> int:
        """The code-point offset of the cursor in :meth:`buffer_text`."""
        return offset_of(self.document.lines, self.cursor_location)

    def statement_to_run(self) -> str | None:
        """The selected text if a selection exists, otherwise the statement at the cursor;
        ``None`` when that holds nothing to run."""
        selected = self.selected_text
        if selected:
            return selected if selected.strip() else None
        return statements.statement_at(self.buffer_text(), self.cursor_offset())

    async def action_cursor_up_or_history(self) -> None:
        if self.selection.is_empty and self.cursor_at_first_line:
            await self.run_action("app.history_previous")
        else:
            self.action_cursor_up()

    async def action_cursor_down_or_history(self) -> None:
        if self.selection.is_empty and self.cursor_at_last_line:
            await self.run_action("app.history_next")
        else:
            self.action_cursor_down()

    def action_cursor_document_start(self) -> None:
        self.move_cursor((0, 0))

    def action_cursor_document_end(self) -> None:
        self.move_cursor(self.document.end)

    def _kill_range(self, to_location: tuple[int, int], leftward: bool) -> None:
        """Deletes the selection, or the cursor..``to_location``, into the kill buffer; a kill
        right after a kill that left the cursor here joins it."""
        if self.read_only:
            return
        before = self.cursor_location
        start, end = self.selection
        if start == end:
            start, end = end, to_location
        if start == end:
            return
        result = self._delete_via_keyboard(start, end)
        if result is None:
            return
        killed = result.replaced_text
        if self._kill_continues and self._kill_location == before:
            self.kill_buffer = killed + self.kill_buffer if leftward else self.kill_buffer + killed
        else:
            self.kill_buffer = killed
        self._last_key_killed = True
        self._kill_location = self.cursor_location

    def action_kill_to_end_of_line(self) -> None:
        """Kills to the line end; at the line end, kills the line break, as Emacs does."""
        if self.cursor_at_end_of_line and not self.cursor_at_last_line:
            self._kill_range((self.cursor_location[0] + 1, 0), leftward=False)
        else:
            self._kill_range(self.get_cursor_line_end_location(), leftward=False)

    def action_delete_to_start_of_line(self) -> None:
        if self.cursor_at_start_of_line:
            self._kill_range(self.get_cursor_left_location(), leftward=True)
        else:
            self._kill_range(self.get_cursor_line_start_location(), leftward=True)

    def action_delete_word_left(self) -> None:
        self._kill_range(self.get_cursor_word_left_location(), leftward=True)

    def action_delete_word_right(self) -> None:
        if self.cursor_at_end_of_text:
            return
        # TextArea's own rule for the word end, which does not skip to the next word's end.
        row, column = self.selection.end
        line = self.document[row][column:]
        match = re.match(r"\s*\w+", line)
        if match:
            to_location = (row, column + match.end())
        elif column == len(self.document[row]) and row < self.document.line_count - 1:
            to_location = (row + 1, 0)
        else:
            to_location = (row, len(self.document[row]))
        self._kill_range(to_location, leftward=False)

    def action_yank(self) -> None:
        if self.read_only or not self.kill_buffer:
            return
        result = self._replace_via_keyboard(self.kill_buffer, *self.selection)
        if result is not None:
            self.move_cursor(result.end_location)

    def action_transpose(self) -> None:
        """Swaps the characters before and at the cursor and moves past them; at the line end,
        swaps the last two characters of the line, as readline does."""
        if self.read_only:
            return
        row, column = self.cursor_location
        line = self.document[row]
        if column == len(line):
            column -= 1
        if column < 1 or len(line) < 2:
            return
        swapped = line[column] + line[column - 1]
        result = self._replace_via_keyboard(swapped, (row, column - 1), (row, column + 1))
        if result is not None:
            self.move_cursor(result.end_location)

    def _build_highlight_map(self) -> None:
        self._line_cache.clear()
        highlights = self._highlights
        highlights.clear()
        lines = self.document.lines
        line_starts = []
        offset = 0
        for line in lines:
            line_starts.append(offset)
            offset += len(line) + 1
        row = 0
        for start, token_type, value in statements.tokens("\n".join(lines)):
            name = highlight_name(token_type)
            if name is None:
                continue
            end = start + len(value)
            while row + 1 < len(lines) and line_starts[row + 1] <= start:
                row += 1
            start_row, end_row = row, row
            while end_row + 1 < len(lines) and line_starts[end_row + 1] < end:
                end_row += 1
            start_column = start - line_starts[start_row]
            end_column = end - line_starts[end_row]
            start_byte = _byte_column(lines[start_row], start_column)
            if start_row == end_row:
                highlights[start_row].append((start_byte, _byte_column(lines[end_row], end_column), name))
                continue
            highlights[start_row].append((start_byte, None, name))
            for middle in range(start_row + 1, end_row):
                highlights[middle].append((0, None, name))
            highlights[end_row].append((0, _byte_column(lines[end_row], end_column), name))


def _byte_column(line: str, column: int) -> int:
    return len(line[:column].encode("utf-8"))
