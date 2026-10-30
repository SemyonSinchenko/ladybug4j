"""The Profile tab's text from the rows of ``QueryResult.get_profile()``."""

from __future__ import annotations

from .status import format_bytes

# The operator metrics every operator line shows; the others are columns only when non-zero.
_FIXED = ("time_nanos", "output_rows")


def format_nanos(nanos: int) -> str:
    """Milliseconds with one decimal, or whole microseconds below 0.1 ms."""
    if nanos < 100_000:
        return f"{nanos / 1_000:.0f} µs"
    return f"{nanos / 1_000_000:,.1f} ms"


def format_seconds(seconds: float) -> str:
    return format_nanos(round(seconds * 1_000_000_000))


def format_metric(metric: str, value: int) -> str:
    if metric.endswith("_nanos"):
        return format_nanos(value)
    if "bytes" in metric:
        return format_bytes(value)
    return f"{value:,}"


def lines(rows: list[dict], first_batch_seconds: float | None, total_seconds: float) -> list[str]:
    """The TUI's own timings, a line per pipeline, then a table of the operators."""
    first = "no batch" if first_batch_seconds is None else format_seconds(first_batch_seconds)
    result = [f"first batch {first} · total {format_seconds(total_seconds)}"]
    pipelines: dict[int, dict[str, int]] = {}
    operators: dict[tuple[int, int], dict] = {}
    metric_order: list[str] = []
    for row in rows:
        pipeline, operator = row["pipeline"], row["operator"]
        if operator == -1:
            pipelines.setdefault(pipeline, {})[row["metric"]] = row["value"]
            continue
        entry = operators.setdefault((pipeline, operator), {"name": row["operator_name"] or "", "metrics": {}})
        entry["metrics"][row["metric"]] = row["value"]
        if row["metric"] not in metric_order:
            metric_order.append(row["metric"])
    for pipeline, metrics in pipelines.items():
        parts = [f"pipeline {pipeline}"]
        if "wall_nanos" in metrics:
            parts.append(f"wall {format_nanos(metrics['wall_nanos'])}")
        if "cpu_nanos" in metrics:
            parts.append(f"cpu {format_nanos(metrics['cpu_nanos'])}")
        if "workers" in metrics:
            workers = metrics["workers"]
            parts.append(f"{workers:,} worker" + ("" if workers == 1 else "s"))
        if "memory_high_water_bytes" in metrics:
            parts.append(f"memory high water {format_bytes(metrics['memory_high_water_bytes'])}")
        result.append("  ".join(parts))
    if not operators:
        return result
    extra = [
        metric
        for metric in metric_order
        if metric not in _FIXED and any(entry["metrics"].get(metric, 0) for entry in operators.values())
    ]
    header = ["pipeline", "operator", "name", "time", "output rows", *(metric.replace("_", " ") for metric in extra)]
    table = [header]
    for (pipeline, operator), entry in operators.items():
        metrics = entry["metrics"]
        table.append(
            [
                str(pipeline),
                str(operator),
                entry["name"],
                format_nanos(metrics.get("time_nanos", 0)),
                f"{metrics.get('output_rows', 0):,}",
                *(format_metric(metric, metrics.get(metric, 0)) for metric in extra),
            ]
        )
    widths = [max(len(line[column]) for line in table) for column in range(len(header))]
    result.append("")
    for line in table:
        cells = [
            cell.ljust(width) if column == 2 else cell.rjust(width) for column, (cell, width) in enumerate(zip(line, widths))
        ]
        result.append("  ".join(cells).rstrip())
    return result
