"""The Cypher editor: a Textual ``TextArea`` highlighted by the Pygments Cypher lexer."""

from __future__ import annotations

from pygments.token import Comment, Keyword, Name, Number, Operator, String
from textual.widgets import TextArea

from . import statements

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
    """A multi-statement Cypher buffer with syntax highlighting.

    Textual highlights only through tree-sitter, and there is no maintained tree-sitter Cypher
    grammar, so this overrides the private ``TextArea._build_highlight_map`` (Textual is pinned
    exactly, and ``test_tui_editor.py`` fails if the hook changes). Textual calls it after every
    edit and fills ``self._highlights[row]`` with ``(start_byte, end_byte | None, name)``
    tuples, whose columns are UTF-8 byte offsets of the row.
    """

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

    def buffer_text(self) -> str:
        """The buffer with ``\\n`` line ends, which :meth:`cursor_offset` counts in."""
        return "\n".join(self.document.lines)

    def cursor_offset(self) -> int:
        """The code-point offset of the cursor in :meth:`buffer_text`."""
        row, column = self.cursor_location
        lines = self.document.lines
        return sum(len(line) + 1 for line in lines[:row]) + column

    def statement_to_run(self) -> str | None:
        """The selected text if a selection exists, otherwise the statement at the cursor;
        ``None`` when that holds nothing to run."""
        selected = self.selected_text
        if selected:
            return selected if selected.strip() else None
        return statements.statement_at(self.buffer_text(), self.cursor_offset())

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
