#!/usr/bin/env python3
"""String facts of one database through the released v0.22.1 `liblbug` (change 135, former
drafts 149 and 150): per STRING property of every node table, the non-null rows, the distinct
values, the rows whose value is pure ASCII, and the repetition (rows / distinct values).

    string_facts.py --db <database> --out <facts.json>

Relationship tables are left out: the workloads filter on node properties.
"""

from __future__ import annotations

import argparse
import ctypes
import json
import sys
import time
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "datasets"))
import native_runner  # noqa: E402


def rows(native, cypher: str) -> list[list[str | None]]:
    """Every row of `cypher` as value texts."""
    lib, capi = native.lib, native.capi
    ref = ctypes.byref
    native.prepare(cypher)
    _, result = native.execute()
    width = lib.lbug_query_result_get_num_columns(ref(result))
    found = []
    row, value = capi.FlatTuple(), capi.Value()
    while lib.lbug_query_result_has_next(ref(result)):
        lib.lbug_query_result_get_next(ref(result), ref(row))
        texts = []
        for index in range(width):
            lib.lbug_flat_tuple_get_value(ref(row), ctypes.c_uint64(index), ref(value))
            texts.append(None if lib.lbug_value_is_null(ref(value))
                         else capi.value_text(lib, value))
            lib.lbug_value_destroy(ref(value))
        lib.lbug_flat_tuple_destroy(ref(row))
        found.append(texts)
    lib.lbug_query_result_destroy(ref(result))
    lib.lbug_prepared_statement_destroy(ref(native.statement))
    native.statement = None
    return found


def main() -> int:
    parser = argparse.ArgumentParser(description="string facts of one database")
    parser.add_argument("--db", type=Path, required=True)
    parser.add_argument("--out", type=Path, required=True)
    args = parser.parse_args()
    native = native_runner.Native(str(native_runner.pinned_library()))
    native.open(str(args.db), 4, 0)
    columns = []
    try:
        tables = [row[1] for row in rows(native, "CALL show_tables() RETURN *")
                  if row[2] == "NODE"]
        for table in tables:
            for info in rows(native, f"CALL table_info('{table}') RETURN *"):
                name, kind = info[1], info[2]
                if kind != "STRING":
                    continue
                started = time.monotonic()
                count, distinct, ascii_rows = rows(
                    native,
                    f"MATCH (n:`{table}`) WHERE n.`{name}` IS NOT NULL RETURN count(*), "
                    f"count(DISTINCT n.`{name}`), "
                    f"sum(CASE WHEN regexp_matches(n.`{name}`, '^[\\\\x00-\\\\x7F]*$') "
                    f"THEN 1 ELSE 0 END)")[0]
                count, distinct = int(count), int(distinct)
                ascii_rows = int(ascii_rows) if ascii_rows is not None else 0
                columns.append({"table": table, "column": name, "rows": count,
                                "distinct": distinct, "asciiRows": ascii_rows,
                                "repetition": count / distinct if distinct else None,
                                "seconds": round(time.monotonic() - started, 2)})
                print(json.dumps(columns[-1]), flush=True)
    finally:
        native.close()
    args.out.parent.mkdir(parents=True, exist_ok=True)
    args.out.write_text(json.dumps({"database": str(args.db), "columns": columns}, indent=2)
                        + "\n")
    return 0


if __name__ == "__main__":
    sys.exit(main())
