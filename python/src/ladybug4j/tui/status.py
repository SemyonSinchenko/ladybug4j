"""The status bar and the pure functions that format its text."""

from __future__ import annotations

from dataclasses import dataclass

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


def memory_summary(rows: list[dict]) -> str:
    """``memory <reserved> / <budget> · results <current>`` from ``Database.memory_status()``
    rows: the ``BUDGET`` rows ``total_bytes`` and ``budget_bytes``, and the ``CLIENT_RESULTS``
    pool's ``current_bytes``."""
    reserved = budget = results = None
    for row in rows:
        section, name, metric, value = row["section"], row["name"], row["metric"], row["value"]
        if section == "BUDGET" and name == "shared":
            continue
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
class Shown:
    """The result the grid shows: rows, batches, and the bytes of their buffers."""

    rows: int = 0
    batches: int = 0
    bytes: int = 0


def memory_lines(rows: list[dict], shown: Shown) -> list[str]:
    """The Memory tab: the budget, each pool, and each holder of a shown or unreleased result."""
    budget: dict[str, int] = {}
    shared: dict[str, int] = {}
    pools: dict[str, dict[str, int]] = {}
    holders: list[tuple[str, int]] = []
    for row in rows:
        section, metric, value = row["section"], row["metric"], row["value"]
        if section == "BUDGET" and row["name"] == "shared":
            shared[metric] = value
        elif section == "BUDGET":
            budget[metric] = value
        elif section == "POOL":
            pools.setdefault(row["name"], {})[metric] = value
        elif section == "HOLDER" and row["pool"] == "CLIENT_RESULTS":
            holders.append((row["name"], value))

    def size(values: dict[str, int], metric: str) -> str:
        return format_bytes(values[metric]) if metric in values else "?"

    result = [
        f"budget {size(budget, 'budget_bytes')} · query limit {size(budget, 'query_limit_bytes')} · "
        f"reserved {size(budget, 'total_bytes')}",
        "",
    ]
    if shared:
        result[1:1] = [
            f"shared by {shared.get('database_count', 0):,} databases: "
            f"{size(shared, 'total_bytes')} / {size(shared, 'budget_bytes')}"
        ]
    table = [["pool", "current", "high water", "share", ""]]
    for name, metrics in pools.items():
        counts = [
            f"{metrics[metric]:,} {label}"
            for metric, label in (("wait_count", "waits"), ("denial_count", "denials"))
            if metrics.get(metric)
        ]
        table.append(
            [name, size(metrics, "current_bytes"), size(metrics, "high_water_bytes"), size(metrics, "share_bytes"), ", ".join(counts)]
        )
    widths = [max(len(line[column]) for line in table) for column in range(len(table[0]))]
    for line in table:
        cells = [cell.ljust(width) if column in (0, 4) else cell.rjust(width) for column, (cell, width) in enumerate(zip(line, widths))]
        result.append("  ".join(cells).rstrip())
    result.append("")
    result.append(
        f"shown result: {shown.rows:,} row" + ("" if shown.rows == 1 else "s")
        + f" in {shown.batches:,} batch" + ("" if shown.batches == 1 else "es")
        + f", {format_bytes(shown.bytes)}"
    )
    if holders:
        result.append("CLIENT_RESULTS holders:")
        width = max(len(name) for name, _ in holders)
        result.extend(f"  {name.ljust(width)}  {format_bytes(value)}" for name, value in holders)
    else:
        result.append("CLIENT_RESULTS holders: none")
    return result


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
