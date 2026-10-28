"""LOC per module, source set, and package: raw, code, comment, and blank lines.

A line counts as code when any non-comment, non-whitespace character occurs on it
(including text-block content); otherwise as comment when it holds comment text,
otherwise as blank. Also writes per-file counts, which later scripts reuse.
"""

import collections

from shared import MODULES, SOURCE_SETS, java_files, package_of, rel, short_package, write_tsv


def classify_lines(text):
    """Returns (code, comment, blank, raw) line counts for Java source text."""
    kinds = line_kinds(text)
    return kinds.count("code"), kinds.count("comment"), kinds.count("blank"), len(kinds)


def line_kinds(text):
    """Returns `code`, `comment`, or `blank` for every line of Java source text."""
    kinds = []
    state = "normal"  # normal, block_comment, string, char, text_block
    lines = text.split("\n")
    if lines and lines[-1] == "":
        lines.pop()
    for line in lines:
        has_code = False
        has_comment = state == "block_comment" and line.strip() != ""
        if state == "text_block":
            has_code = True
        i = 0
        n = len(line)
        while i < n:
            ch = line[i]
            if state == "block_comment":
                if line.startswith("*/", i):
                    state = "normal"
                    i += 2
                    continue
                if not ch.isspace():
                    has_comment = True
                i += 1
            elif state == "text_block":
                has_code = True
                if ch == "\\":
                    i += 2
                    continue
                if line.startswith('"""', i):
                    state = "normal"
                    i += 3
                    continue
                i += 1
            elif state in ("string", "char"):
                has_code = True
                quote = '"' if state == "string" else "'"
                if ch == "\\":
                    i += 2
                    continue
                if ch == quote:
                    state = "normal"
                i += 1
            else:
                if line.startswith("//", i):
                    has_comment = True
                    break
                if line.startswith("/*", i):
                    state = "block_comment"
                    has_comment = True
                    i += 2
                    continue
                if line.startswith('"""', i):
                    state = "text_block"
                    has_code = True
                    i += 3
                    continue
                if ch == '"':
                    state = "string"
                    has_code = True
                elif ch == "'":
                    state = "char"
                    has_code = True
                elif not ch.isspace():
                    has_code = True
                i += 1
        if state in ("string", "char"):
            state = "normal"  # unterminated literal: Java forbids it, keep lexing robust
        if has_code:
            kinds.append("code")
        elif has_comment:
            kinds.append("comment")
        else:
            kinds.append("blank")
    return kinds


def main():
    package_rows = collections.defaultdict(lambda: [0, 0, 0, 0, 0])
    module_rows = collections.defaultdict(lambda: [0, 0, 0, 0, 0])
    file_rows = []
    for module in MODULES:
        for source_set in SOURCE_SETS:
            for path in java_files(module, source_set):
                with open(path, encoding="utf-8") as source:
                    text = source.read()
                code, comment, blank, raw = classify_lines(text)
                package = short_package(package_of(path, module, source_set))
                file_rows.append((module, source_set, rel(path), raw, code, comment, blank))
                for bucket in (package_rows[(module, source_set, package)],
                               module_rows[(module, source_set)]):
                    bucket[0] += 1
                    bucket[1] += raw
                    bucket[2] += code
                    bucket[3] += comment
                    bucket[4] += blank
    columns = ["module", "source_set", "package", "files", "raw", "code", "comment", "blank"]
    rows = [(m, s, "(all)", *v) for (m, s), v in sorted(module_rows.items())]
    rows += [(m, s, p, *v) for (m, s, p), v in sorted(package_rows.items())]
    write_tsv("loc.tsv", "python3 scripts/loc.py", columns, rows)
    write_tsv("loc-files.tsv", "python3 scripts/loc.py",
              ["module", "source_set", "file", "raw", "code", "comment", "blank"],
              sorted(file_rows))


if __name__ == "__main__":
    main()
