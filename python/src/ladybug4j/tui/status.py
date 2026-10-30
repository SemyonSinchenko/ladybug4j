"""The status bar and the pure functions that format its text."""

from __future__ import annotations

from dataclasses import dataclass

import pyarrow as pa
from textual.widgets import Static

IDLE = "idle"
RUNNING = "running"
CANCELLING = "cancelling"
DONE = "done"
CUT = "cut"
CANCELLED = "cancelled"
FAILED = "failed"

_UNITS = ("B", "KiB", "MiB", "GiB", "TiB")


def format_bytes(count: int) -> str:
    """``count`` in binary units, such as ``1.5 MiB``."""
    value = float(count)
    for unit in _UNITS:
        if value < 1024 or unit == _UNITS[-1]:
            return f"{count} B" if unit == "B" else f"{value:.1f} {unit}"
        value /= 1024
    raise AssertionError("unreachable")


def format_elapsed(seconds: float) -> str:
    if seconds < 10:
        return f"{seconds:.2f} s"
    if seconds < 60:
        return f"{seconds:.1f} s"
    minutes, rest = divmod(int(seconds), 60)
    return f"{minutes} min {rest:02d} s"


def memory_summary(table: pa.Table) -> str:
    """``memory <reserved> / <budget> · results <current>`` from a ``Database.memory_status()``
    table: the ``BUDGET`` rows ``total_bytes`` and ``budget_bytes``, and the ``CLIENT_RESULTS``
    pool's ``current_bytes``."""
    reserved = budget = results = None
    sections, names, metrics, values = (table.column(name).to_pylist() for name in ("section", "name", "metric", "value"))
    for section, name, metric, value in zip(sections, names, metrics, values):
        if section == "BUDGET" and metric == "total_bytes":
            reserved = value
        elif section == "BUDGET" and metric == "budget_bytes":
            budget = value
        elif section == "POOL" and name == "CLIENT_RESULTS" and metric == "current_bytes":
            results = value
    if reserved is None or budget is None or results is None:
        return "memory unknown"
    return f"memory {format_bytes(reserved)} / {format_bytes(budget)} · results {format_bytes(results)}"


@dataclass(frozen=True)
class Status:
    """What the status bar shows; ``note`` is a short message such as "nothing to run"."""

    state: str = IDLE
    elapsed: float | None = None
    rows: int | None = None
    max_rows: int | None = None
    memory: str = ""
    note: str = ""


def status_text(status: Status) -> str:
    parts: list[str] = []
    state, elapsed, rows = status.state, status.elapsed, status.rows
    if state in (CANCELLED, FAILED):
        parts.append(f"{state} after {format_elapsed(elapsed or 0.0)}")
    else:
        parts.append("done" if state == CUT else state)
        if elapsed is not None:
            parts.append(format_elapsed(elapsed))
    if rows is not None and state not in (CANCELLED, FAILED):
        if state == CUT:
            parts.append(f"first {status.max_rows:,} rows (result cut at the row limit)")
        else:
            parts.append(f"{rows:,} row" + ("" if rows == 1 else "s"))
    if status.note:
        parts.append(status.note)
    if status.memory:
        parts.append(status.memory)
    return " · ".join(parts)


class StatusBar(Static):
    """One line at the bottom: state, elapsed time, rows, and memory."""

    DEFAULT_CSS = """
    StatusBar {
        height: 1;
        background: $panel;
        padding: 0 1;
    }
    """

    def __init__(self) -> None:
        super().__init__("", markup=False)
        self.status = Status()

    def show(self, status: Status) -> None:
        self.status = status
        self.update(status_text(status))
