"""The interactive terminal application of ``ladybug4j``, built on the public API only.

Needs the ``tui`` extra: ``pip install 'ladybug4j[tui]'``.
"""

from __future__ import annotations

from pathlib import Path

from ladybug4j import Database


def run(database: Database, max_rows: int = 10_000, state_dir: Path | None = None) -> None:
    """Runs the terminal application on ``database`` until the user quits.

    Each result shows at most ``max_rows`` rows. Statement history is kept in ``state_dir``,
    by default ``$XDG_STATE_HOME/ladybug4j``. Quitting closes ``database``.
    """
    from .app import TuiApp

    TuiApp(database, max_rows, state_dir).run()


__all__ = ["run"]
