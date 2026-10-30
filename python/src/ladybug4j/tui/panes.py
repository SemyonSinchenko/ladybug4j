"""The Explain, Profile, and Memory tabs: plain text in a scroll container."""

from __future__ import annotations

from rich.text import Text
from textual.app import ComposeResult
from textual.containers import VerticalScroll
from textual.widgets import Static

from . import keys


class Pane(VerticalScroll):
    """Text shown as is, never as markup."""

    BINDINGS = keys.bindings(keys.PANE)
    DEFAULT_CSS = """
    Pane {
        height: 1fr;
        padding: 0 1;
    }
    Pane > Static {
        width: auto;
    }
    """

    def __init__(self, text: str = "", **kwargs) -> None:
        super().__init__(**kwargs)
        self._text = Text(text)

    def compose(self) -> ComposeResult:
        yield Static(self._text, markup=False)

    @property
    def text(self) -> str:
        return self._text.plain

    def show(self, text: Text | str) -> None:
        self._text = text if isinstance(text, Text) else Text(text)
        self.query_one(Static).update(self._text)
        self.scroll_home(animate=False)


class ExplainPane(Pane):
    def __init__(self, **kwargs) -> None:
        super().__init__("Press f3 for the plan of the statement at the cursor, f4 for its code generation report.", **kwargs)

    def show_explanation(self, title: str, body: str) -> None:
        text = Text(title, "bold")
        text.append("\n\n")
        text.append(body)
        self.show(text)


class ProfilePane(Pane):
    def __init__(self, **kwargs) -> None:
        super().__init__("Run a query to see its profile.", **kwargs)


class MemoryPane(Pane):
    pass
