"""Helpers for Textual pilot tests of the TUI: plain sync tests call :func:`run_app`."""

from __future__ import annotations

import asyncio
import time

from ladybug4j.tui.app import TuiApp
from ladybug4j.tui.editor import CypherEditor
from ladybug4j.tui.grid import ResultGrid
from ladybug4j.tui.status import StatusBar, status_text

WAIT_SECONDS = 30.0


def run_app(app: TuiApp, scenario, size=(100, 30)) -> None:
    """Runs ``await scenario(app, pilot)`` inside ``app.run_test`` with a bounded timeout."""

    async def main():
        async with app.run_test(size=size) as pilot:
            await wait_until(pilot, lambda: "memory " in status(app))
            await scenario(app, pilot)

    asyncio.run(asyncio.wait_for(main(), timeout=120))


async def wait_until(pilot, condition, timeout: float = WAIT_SECONDS, message: str = "") -> None:
    deadline = time.monotonic() + timeout
    while not condition():
        if time.monotonic() > deadline:
            raise AssertionError(f"condition not met within {timeout} s {message}")
        await pilot.pause(0.02)


async def side_workers_idle(app: TuiApp, pilot) -> None:
    """Waits until no memory, catalog, completion, or explain read runs, so none holds a table."""
    await wait_until(
        pilot,
        lambda: all(worker.is_finished for worker in app.workers if worker.group != "query"),
        message="for the side workers",
    )


def editor(app: TuiApp) -> CypherEditor:
    return app.query_one(CypherEditor)


def grid(app: TuiApp) -> ResultGrid:
    return app.query_one(ResultGrid)


def status(app: TuiApp) -> str:
    return status_text(app.query_one(StatusBar).status)


def state(app: TuiApp) -> str:
    return app.query_one(StatusBar).status.state


def grid_lines(app: TuiApp, count: int) -> list[str]:
    return [grid(app).render_line(y).text.rstrip() for y in range(count)]


async def run_statement(app: TuiApp, pilot, text: str, cursor=None) -> None:
    """Loads ``text`` into the editor, presses the run key, and waits until the query ends."""
    editor(app).load_text(text)
    editor(app).move_cursor(cursor if cursor is not None else editor(app).document.end)
    await pilot.press("ctrl+r")
    await wait_until(pilot, lambda: not app.running, message=f"for {text!r}")
    await pilot.pause()
