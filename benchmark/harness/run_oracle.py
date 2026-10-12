#!/usr/bin/env python3
"""Run recorded queries against the pinned native shell and emit JSONL results.

Each input record declares ``id``, ``fixture``, ``query``, ``parameters`` (empty
for the v0.21.1 shell protocol), ``schema`` and ``ordering``. The runner captures
name/type metadata through the pinned box printer, captures values through the
jsonlines printer, validates both against the record, and preserves JSON nulls.
"""

from __future__ import annotations

import argparse
import json
import re
import subprocess
import sys
import tempfile
from pathlib import Path

FIXTURES = Path(__file__).resolve().parent / "fixtures" / "data"
NOISE_PREFIXES = ("-- Processing:", "Opening the database", "Enter \":help\"", "Warning:")


def execute(
    binary: Path, database: Path, query: str, output_mode: str = "jsonlines"
) -> subprocess.CompletedProcess:
    with tempfile.TemporaryDirectory() as tmp:
        cmd = [str(binary), str(database), "-m", output_mode, "-s", "-b", "-p", tmp, "-r"]
        batch = query.rstrip().rstrip(";") + ";\n:quit\n"
        return subprocess.run(cmd, input=batch, capture_output=True, text=True, timeout=300)


def split_rows(raw_stdout: str) -> tuple[list[dict], str | None, bool]:
    """Return rows, native error text, and whether parsing itself failed."""
    rows: list[dict] = []
    for line in raw_stdout.splitlines():
        stripped = line.strip()
        if not stripped or stripped.startswith(NOISE_PREFIXES):
            continue
        if (
            stripped.startswith("Error:")
            or stripped.startswith("Binder exception:")
            or stripped.startswith("Runtime exception:")
        ):
            return rows, stripped, False
        try:
            record = json.loads(stripped)
        except json.JSONDecodeError as failure:
            return rows, f"unparseable oracle output line ({failure}): {stripped!r}", True
        if not isinstance(record, dict):
            return rows, f"unexpected oracle output record: {stripped!r}", True
        rows.append(record)
    return rows, None, False


ANSI_ESCAPE = re.compile(r"\x1b(?:[@-_]|\[[0-?]*[ -/]*[@-~])")


def capture_schema(raw_stdout: str) -> list[dict]:
    """Parse the name/type header emitted by the pinned v0.21.1 box printer."""
    clean = ANSI_ESCAPE.sub("", raw_stdout)
    header_rows = []
    for line in clean.splitlines():
        if line.startswith("├"):
            break
        if line.startswith("│"):
            header_rows.append([cell.strip() for cell in line.split("│")[1:-1]])
    if len(header_rows) < 2 or len(header_rows[0]) != len(header_rows[1]):
        raise ValueError(f"native box output did not contain a schema header: {raw_stdout!r}")
    return [
        {"name": name, "type": logical_type}
        for name, logical_type in zip(header_rows[0], header_rows[1])
    ]


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("scripts", help="JSONL query-script file")
    parser.add_argument("--binary", required=True, help="pinned lbug shell binary")
    parser.add_argument("--out", default=None, help="output JSONL path")
    args = parser.parse_args()

    scripts_path = Path(args.scripts)
    out_path = Path(args.out) if args.out else scripts_path.with_suffix(".results.jsonl")
    binary = Path(args.binary).resolve()
    if not binary.is_file():
        raise SystemExit(f"error: native binary not found: {binary}")

    results = []
    runner_failures = 0
    for line_number, line in enumerate(scripts_path.read_text().splitlines(), 1):
        line = line.strip()
        if not line or line.startswith("#"):
            continue
        record = json.loads(line)
        parameters = record.get("parameters", [])
        if parameters:
            raise SystemExit(
                f"error: {scripts_path}:{line_number}: v0.21.1 shell protocol cannot bind parameters; "
                "record a literal fixture query instead"
            )
        declared_schema = record["schema"]
        declared_columns = [column["name"] for column in declared_schema]
        ordering = record["ordering"]
        if ordering not in {"ordered", "unordered"}:
            raise SystemExit(f"error: invalid ordering metadata {ordering!r}")

        fixture = FIXTURES / record["fixture"]
        if not fixture.is_file() and not fixture.is_dir():
            raise SystemExit(f"error: fixture {record['fixture']!r} not found at {fixture}")

        process = execute(binary, fixture, record["query"])
        rows, output_error, parse_failed = split_rows(process.stdout)
        process_error = None
        if process.returncode != 0:
            process_error = f"native shell exited {process.returncode}: {process.stderr.strip()}"
        elif process.stderr.strip():
            process_error = process.stderr.strip()

        schema_error = None
        captured_schema = []
        if process_error is None and output_error is None:
            schema_process = execute(binary, fixture, record["query"], "box")
            try:
                captured_schema = capture_schema(schema_process.stdout)
            except ValueError as failure:
                schema_error = str(failure)
            expected_name_types = [
                {"name": column["name"], "type": column["type"]}
                for column in declared_schema
            ]
            if captured_schema != expected_name_types:
                schema_error = (
                    f"captured schema {captured_schema!r} does not match declared "
                    f"schema {expected_name_types!r}"
                )
        for row in rows:
            if list(row) != declared_columns:
                schema_error = (
                    f"oracle columns {list(row)!r} do not match declared schema {declared_columns!r}"
                )
                break
        error = process_error or output_error or schema_error
        expected_error = bool(record.get("expect-error", False))
        if parse_failed or schema_error or process_error or (error is not None) != expected_error:
            runner_failures += 1

        results.append(
            {
                "id": record["id"],
                "fixture": record["fixture"],
                "query": record["query"],
                "parameters": parameters,
                "schema": [
                    {
                        **column,
                        "nullable": declared_schema[index]["nullable"],
                    }
                    for index, column in enumerate(captured_schema)
                ]
                if captured_schema
                else declared_schema,
                "rows": [[row[column] for column in declared_columns] for row in rows],
                "row-count": len(rows),
                "error": error,
                "raw-stdout": process.stdout,
                "raw-stderr": process.stderr,
                "ordering": ordering,
            }
        )

    out_path.write_text("".join(json.dumps(result) + "\n" for result in results))
    print(f"wrote {len(results)} oracle results to {out_path} ({runner_failures} runner failures)")
    return 1 if runner_failures else 0


if __name__ == "__main__":
    sys.exit(main())
