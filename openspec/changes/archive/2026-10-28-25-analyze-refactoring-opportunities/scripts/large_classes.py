"""Main source files over 600 raw lines, with member counts from `javap -p` and fan from data/fan.tsv.

Run after loc.py and deps.py.
"""

import os
import re

from shared import DATA, JDK_BIN, REPO, classes_dir, run, write_tsv

COMMAND = "python3 scripts/large_classes.py"
THRESHOLD = 600
MEMBER_RE = re.compile(r"^  (?P<declaration>.*?);$")


def read_tsv(name):
    with open(os.path.join(DATA, name), encoding="utf-8") as source:
        lines = [line.rstrip("\n").split("\t") for line in source if not line.startswith("#")]
    header, rows = lines[0], lines[1:]
    return [dict(zip(header, row)) for row in rows]


def member_counts(module, source_file):
    base = classes_dir(module, "main")
    relative = source_file.split("/src/main/java/", 1)[1][:-len(".java")]
    directory = os.path.join(base, os.path.dirname(relative))
    stem = os.path.basename(relative)
    class_files = sorted(
        os.path.join(directory, name) for name in os.listdir(directory)
        if name == stem + ".class" or name.startswith(stem + "$")
    )
    output = run([os.path.join(JDK_BIN, "javap"), "-p", os.path.join(directory, stem + ".class")])
    methods = fields = 0
    for line in output.split("\n"):
        match = MEMBER_RE.match(line)
        if not match:
            continue
        if "(" in match.group("declaration"):
            methods += 1
        else:
            fields += 1
    return methods, fields, len(class_files) - 1


def main():
    files = [row for row in read_tsv("loc-files.tsv") if row["source_set"] == "main" and int(row["raw"]) > THRESHOLD]
    fan = {(row["module"], row["name"]): row for row in read_tsv("fan.tsv") if row["level"] == "class"}
    rows = []
    for row in sorted(files, key=lambda r: -int(r["raw"])):
        module = row["module"]
        class_name = row["file"].split("/src/main/java/io/github/semyonsinchenko/ladybug4j/", 1)[1]
        class_name = class_name[:-len(".java")].replace("/", ".")
        methods, fields, nested = member_counts(module, row["file"])
        fan_row = fan.get((module, class_name), {})
        rows.append((module, class_name, row["raw"], row["code"], methods, fields, nested,
                     fan_row.get("fan_in_main", "-"), fan_row.get("fan_out_main", "-"),
                     fan_row.get("fan_in_test", "-")))
    write_tsv("large-classes.tsv", COMMAND,
              ["module", "class", "raw_loc", "code_loc", "top_level_methods", "top_level_fields",
               "nested_class_files", "fan_in_main", "fan_out_main", "fan_in_test"], rows)


if __name__ == "__main__":
    main()
