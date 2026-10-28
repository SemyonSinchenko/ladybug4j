"""Support-registry ceremony: data lines vs code lines per *Contracts class and SupportMatrix.

Per code line (comment and blank lines excluded, as in loc.py) the line is:
- `entry`: inside a `static final SupportEntry` field initializer (the registry data);
- `listing`: inside a method that only lists entries (`all()` returning `List.of(...)`);
- `code`: anything else (imports, class shell, helpers, validation).
Also counts SupportEntry fields declared outside the *Contracts classes.
"""

import os
import re

from loc import line_kinds
from shared import REPO, main_sources, rel, write_tsv

COMMAND = "python3 scripts/registry.py"
ENTRY_START = re.compile(r"\bstatic\s+final\s+SupportEntry\s+\w+\s*=")
LIST_START = re.compile(r"\bList<SupportEntry>\s+all\(\)")


def code_lines(text):
    """Line indices that loc.py counts as code."""
    return {index for index, kind in enumerate(line_kinds(text)) if kind == "code"}


def analyze(path):
    with open(path, encoding="utf-8") as source:
        text = source.read()
    lines = text.split("\n")
    code = code_lines(text)
    entry = listing = other = 0
    entries = 0
    state = None
    depth = 0
    for index, line in enumerate(lines):
        if index not in code:
            continue
        stripped = line.split("//", 1)[0]
        if state is None and ENTRY_START.search(stripped):
            state = "entry"
            entries += 1
        elif state is None and LIST_START.search(stripped):
            state = "listing"
            depth = 0
        if state == "entry":
            entry += 1
            if stripped.rstrip().endswith(";"):
                state = None
        elif state == "listing":
            listing += 1
            depth += stripped.count("{") - stripped.count("}")
            if depth <= 0 and "}" in stripped:
                state = None
        else:
            other += 1
    return entries, entry, listing, other, len(line_kinds(text))


def main():
    rows = []
    outside = []
    for module, path in main_sources():
        name = os.path.basename(path)
        if name.endswith("Contracts.java") or name == "SupportMatrix.java":
            entries, entry, listing, other, raw = analyze(path)
            rows.append((module, rel(path), raw, entries, entry, listing, other))
        else:
            with open(path, encoding="utf-8") as source:
                count = len(ENTRY_START.findall(source.read()))
            if count:
                outside.append((module, rel(path), count))
    total = [sum(row[i] for row in rows) for i in range(2, 7)]
    rows.append(("(all)", "(all registry classes)", *total))
    write_tsv("registry.tsv", COMMAND,
              ["module", "file", "raw", "support_entries", "entry_code_lines", "listing_code_lines",
               "other_code_lines"], rows)
    write_tsv("registry-entries-outside-contracts.tsv", COMMAND, ["module", "file", "support_entries"],
              outside)


if __name__ == "__main__":
    main()
