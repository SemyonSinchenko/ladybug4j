"""The context help line at the bottom and the key map screen, both from the key table."""

from __future__ import annotations

from rich.cells import cell_len
from rich.style import Style
from rich.text import Text
from textual.app import ComposeResult
from textual.containers import Vertical, VerticalScroll
from textual.screen import ModalScreen
from textual.widget import Widget
from textual.widgets import Static

from . import keys
from .keys import KEY_MAP

SEPARATOR = " | "


def help_line(entries: list[tuple[str, str]], width: int, key_style: Style | str = "") -> Text:
    """``description: key`` entries joined by ``|``; the last entry always stays, and entries
    before it are dropped from the end until the line fits ``width``."""
    *ranked, last = entries
    while ranked and cell_len(SEPARATOR.join(f"{d}: {k}" for d, k in [*ranked, last])) > width:
        ranked.pop()
    text = Text(no_wrap=True, overflow="crop")
    for index, (description, key) in enumerate([*ranked, last]):
        if index:
            text.append(SEPARATOR, "dim")
        text.append(f"{description}: ")
        text.append(key, key_style)
    return text


class HelpLine(Widget):
    """One line with the most common keys of the region that has focus."""

    DEFAULT_CSS = """
    HelpLine {
        height: 1;
        padding: 0 1;
    }
    """

    def __init__(self) -> None:
        super().__init__()
        self.help_region = keys.EDITOR

    def show(self, region: str) -> None:
        if region != self.help_region:
            self.help_region = region
            self.refresh()

    @property
    def text(self) -> str:
        return self.render().plain

    def render(self) -> Text:
        accent = self.app.current_theme.accent if self.is_attached else None
        style = Style(color=accent, bold=True) if accent else Style(bold=True)
        return help_line(keys.help_entries(self.help_region), max(self.content_size.width, 1), style)


def key_map_text(regions: list[str]) -> tuple[Text, set[str]]:
    """Each region's heading and rows, then the rows that work everywhere; also returns the
    key names listed."""
    text = Text()
    listed: set[str] = set()
    sections = [*regions, keys.GLOBAL]
    rows_by_section = [keys.rows(region) for region in sections]
    width = max(len(", ".join(keys.display(key) for key in row.keys)) for rows in rows_by_section for row in rows)
    for index, (region, rows) in enumerate(zip(sections, rows_by_section)):
        if index:
            text.append("\n")
        text.append(keys.REGION_TITLES[region] + "\n", "bold underline")
        for row in rows:
            shown = ", ".join(keys.display(key) for key in row.keys)
            text.append(f"  {shown:<{width}}", "bold")
            text.append(f"  {row.description}\n")
            listed.update(row.keys)
    return text, listed


class KeyMapList(VerticalScroll):
    BINDINGS = keys.bindings(KEY_MAP, actions={"scroll_up", "scroll_down", "scroll_home", "scroll_end"})


class KeyMapScreen(ModalScreen[None], inherit_bindings=False):
    """Every key of the region that had focus, then every key that works everywhere."""

    BINDINGS = keys.bindings(KEY_MAP, actions={"close"})
    DEFAULT_CSS = """
    KeyMapScreen {
        align: center middle;
    }
    KeyMapScreen > Vertical {
        width: 90%;
        max-width: 100;
        height: 90%;
        border: round $accent;
        background: $surface;
        padding: 0 1;
    }
    KeyMapScreen KeyMapList {
        height: 1fr;
    }
    KeyMapScreen .hint {
        height: 1;
        color: $text-muted;
    }
    """

    def __init__(self, regions: list[str]) -> None:
        super().__init__()
        self.regions = regions
        self.text, self.listed_keys = key_map_text(regions)

    def compose(self) -> ComposeResult:
        close = next(row for row in keys.rows(KEY_MAP) if row.action == "close")
        with Vertical():
            with KeyMapList():
                yield Static(self.text, markup=False)
            yield Static(f"{close.description}: {', '.join(keys.display(key) for key in close.keys)}", classes="hint", markup=False)

    def on_mount(self) -> None:
        self.query_one(KeyMapList).focus()

    def action_close(self) -> None:
        self.dismiss()
