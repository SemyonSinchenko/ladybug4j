"""The TUI's statement history, persisted as JSON Lines, one statement per line."""

from __future__ import annotations

import json
import logging
import os
from pathlib import Path

logger = logging.getLogger("ladybug4j")

KEPT_ENTRIES = 1_000
# The file is rewritten with the latest KEPT_ENTRIES once it grows beyond this many lines.
REWRITE_ABOVE_LINES = 2_000
FILE_NAME = "tui-history"


def default_state_directory() -> Path:
    """``$XDG_STATE_HOME/ladybug4j``, by default ``~/.local/state/ladybug4j``."""
    state_home = os.environ.get("XDG_STATE_HOME") or os.path.join(os.path.expanduser("~"), ".local", "state")
    return Path(state_home) / "ladybug4j"


class History:
    """The latest statements, oldest first, with a browsing position and the unsaved buffer
    (the draft) that browsing started from.

    Read and write failures are logged and ignored: the history then lives in memory only.
    """

    def __init__(self, state_directory: Path) -> None:
        self._path = state_directory / FILE_NAME
        self._entries: list[str] = []
        self._file_lines = 0
        self._position = 0
        self._draft = ""
        try:
            with open(self._path, encoding="utf-8") as file:
                for line in file:
                    self._file_lines += 1
                    try:
                        entry = json.loads(line)
                    except ValueError:
                        continue
                    if isinstance(entry, str):
                        self._entries.append(entry)
        except FileNotFoundError:
            pass
        except (OSError, UnicodeDecodeError) as failure:
            logger.warning("the TUI history %s cannot be read: %s", self._path, failure)
        self._entries = self._entries[-KEPT_ENTRIES:]
        self._position = len(self._entries)

    @property
    def entries(self) -> list[str]:
        return list(self._entries)

    def append(self, statement: str) -> None:
        """Adds ``statement`` unless it equals the latest entry, and resets browsing."""
        if not self._entries or self._entries[-1] != statement:
            self._entries.append(statement)
            del self._entries[:-KEPT_ENTRIES]
            self._write(statement)
        self._position = len(self._entries)
        self._draft = ""

    def previous(self, draft: str = "") -> str | None:
        """The entry before the browsing position, or ``None`` at the oldest; the first step
        back from the latest keeps ``draft``, the buffer it replaces."""
        if self._position == 0:
            return None
        if self._position == len(self._entries):
            self._draft = draft
        self._position -= 1
        return self._entries[self._position]

    def next(self) -> str | None:
        """The entry after the browsing position; the kept draft past the latest, ``None``
        when not browsing."""
        if self._position >= len(self._entries):
            return None
        self._position += 1
        return self._entries[self._position] if self._position < len(self._entries) else self._draft

    def _write(self, statement: str) -> None:
        try:
            self._path.parent.mkdir(parents=True, exist_ok=True)
            if self._file_lines + 1 > REWRITE_ABOVE_LINES:
                temporary = self._path.with_name(FILE_NAME + ".tmp")
                with open(temporary, "w", encoding="utf-8") as file:
                    file.writelines(json.dumps(entry) + "\n" for entry in self._entries)
                os.replace(temporary, self._path)
                self._file_lines = len(self._entries)
            else:
                with open(self._path, "a", encoding="utf-8") as file:
                    file.write(json.dumps(statement) + "\n")
                self._file_lines += 1
        except OSError as failure:
            logger.warning("the TUI history %s cannot be written: %s", self._path, failure)
