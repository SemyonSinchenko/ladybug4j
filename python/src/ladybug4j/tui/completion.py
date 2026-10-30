"""The completion menu and the pure helpers between buffer offsets and editor locations.

Offsets count code points in the buffer joined with ``\\n``, which is what Python ``str``
indices and the engine's completion cursor count.
"""

from __future__ import annotations

from dataclasses import dataclass

from rich.text import Text
from textual.widgets import OptionList
from textual.widgets.option_list import Option

MAX_ROWS = 10
KIND_TEXT = {"KEYWORD": "keyword", "LABEL": "label", "REL_TYPE": "rel type", "PROPERTY": "property"}


def offset_of(lines: list[str], location: tuple[int, int]) -> int:
    row, column = location
    return sum(len(line) + 1 for line in lines[:row]) + column


def location_of(lines: list[str], offset: int) -> tuple[int, int]:
    """The ``(row, column)`` of ``offset``; an offset past the end is the end."""
    for row, line in enumerate(lines):
        if offset <= len(line):
            return row, offset
        offset -= len(line) + 1
    return len(lines) - 1, len(lines[-1])


def triggers_completion(text: str, offset: int) -> bool:
    """Whether the character before ``offset`` continues a word worth completing."""
    if offset == 0:
        return False
    character = text[offset - 1]
    return character.isalnum() or character in "_:."


@dataclass(frozen=True)
class CompletionRequest:
    generation: int
    text: str
    cursor: int
    span_start: int
    statement: str

    @property
    def relative_cursor(self) -> int:
        return self.cursor - self.span_start


@dataclass(frozen=True)
class Candidate:
    text: str
    kind: str
    # Where the replaced word starts, as a buffer offset.
    replace_start: int


class CompletionMenu(OptionList, can_focus=False, inherit_bindings=False):
    """Candidates below the cursor; never focused, the app's keys move and insert."""

    DEFAULT_CSS = """
    CompletionMenu {
        layer: overlay;
        position: absolute;
        display: none;
        width: auto;
        min-width: 20;
        max-width: 60;
        height: auto;
        max-height: 12;
        border: round $accent;
        padding: 0;
    }
    """

    def __init__(self, **kwargs) -> None:
        super().__init__(**kwargs)
        self.candidates: list[Candidate] = []
        self.request: CompletionRequest | None = None

    @property
    def is_open(self) -> bool:
        return self.display

    def open(self, request: CompletionRequest, candidates: list[Candidate], x: int, y: int) -> None:
        self.request = request
        self.candidates = candidates
        self.clear_options()
        self.add_options(
            Option(Text.assemble(candidate.text, "  ", (KIND_TEXT.get(candidate.kind, candidate.kind.lower()), "dim")))
            for candidate in candidates
        )
        self.styles.offset = (x, y)
        self.display = True
        self.highlighted = 0

    def close(self) -> None:
        self.display = False
        self.request = None
        self.candidates = []
        self.clear_options()

    def selected(self) -> Candidate | None:
        index = self.highlighted
        return None if index is None or not self.candidates else self.candidates[index]
