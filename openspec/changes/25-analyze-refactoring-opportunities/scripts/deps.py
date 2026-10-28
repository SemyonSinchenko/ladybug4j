"""Class and package dependencies from bytecode (`jdeps -verbose:class -filter:none`).

Writes:
- data/class-edges.tsv: deduplicated edges between top-level project classes
  (nested, anonymous, and synthetic classes fold into their top-level class);
- data/fan.tsv: fan-in/fan-out per package and per top-level class, over main code,
  plus inbound edges from test/testFixtures/jmh code;
- data/module-edges.tsv: module edges derived from main bytecode compared with
  main/src/test/resources/dependency-edges.json.
"""

import collections
import json
import os
import re

from shared import JDK_BIN, MODULES, REPO, ROOT_PACKAGE_DOTS, classes_dir, run, short_package, write_tsv

COMMAND = "python3 scripts/deps.py"
SOURCE_SETS = ["main", "testFixtures", "test", "jmh"]
EDGE_RE = re.compile(r"^\s+(\S+)\s+->\s+(\S+)\s")
DECLARED_RE = re.compile(r'^\s*(?:api|implementation)\(project\(":([a-z]+)"\)\)', re.MULTILINE)


def declared_edges(module):
    path = os.path.join(REPO, module, "build.gradle.kts")
    if not os.path.exists(path):
        return set()
    with open(path, encoding="utf-8") as build_file:
        return set(DECLARED_RE.findall(build_file.read()))


def top_level(name):
    package, _, simple = name.rpartition(".")
    return package + "." + simple.split("$", 1)[0]


def package_of(name):
    return name.rpartition(".")[0]


def class_index():
    owner = {}
    for module in MODULES:
        for source_set in SOURCE_SETS:
            base = classes_dir(module, source_set)
            for directory, _, names in os.walk(base):
                for name in names:
                    if name.endswith(".class") and name != "module-info.class":
                        relative = os.path.relpath(os.path.join(directory, name), base)
                        class_name = relative[:-len(".class")].replace(os.sep, ".")
                        owner.setdefault(top_level(class_name), (module, source_set))
    return owner


def edges(owner):
    class_path = ":".join(
        classes_dir(m, s) for m in MODULES for s in SOURCE_SETS if os.path.isdir(classes_dir(m, s))
    )
    result = set()
    for module in MODULES:
        for source_set in SOURCE_SETS:
            base = classes_dir(module, source_set)
            if not os.path.isdir(base) or not any(files for _, _, files in os.walk(base)):
                continue
            output = run([os.path.join(JDK_BIN, "jdeps"), "-verbose:class", "-filter:none",
                          "--multi-release", "25", "-cp", class_path, base], timeout=600)
            for line in output.split("\n"):
                match = EDGE_RE.match(line)
                if not match:
                    continue
                source, target = top_level(match.group(1)), top_level(match.group(2))
                if source != target and target.startswith(ROOT_PACKAGE_DOTS) and target in owner:
                    result.add((source, target))
    return sorted(result)


def main():
    owner = class_index()
    all_edges = edges(owner)
    write_tsv("class-edges.tsv", COMMAND,
              ["source", "source_module", "source_set", "target", "target_module", "target_source_set"],
              [(s, *owner[s], t, *owner[t]) for s, t in all_edges])

    main_classes = sorted(c for c, (_, s) in owner.items() if s == "main")
    fan_in = collections.defaultdict(set)
    fan_out = collections.defaultdict(set)
    test_in = collections.defaultdict(set)
    package_in = collections.defaultdict(set)
    package_out = collections.defaultdict(set)
    package_test_in = collections.defaultdict(set)
    module_edges = collections.defaultdict(set)
    for source, target in all_edges:
        source_module, source_set = owner[source]
        target_module, target_set = owner[target]
        if target_set != "main":
            continue
        if source_set == "main":
            fan_in[target].add(source)
            fan_out[source].add(target)
            if package_of(source) != package_of(target):
                package_in[(target_module, package_of(target))].add(package_of(source))
                package_out[(source_module, package_of(source))].add(package_of(target))
            if source_module != target_module:
                module_edges[source_module].add(target_module)
        else:
            test_in[target].add(source)
            if package_of(source) != package_of(target):
                package_test_in[(target_module, package_of(target))].add(package_of(source))
    rows = []
    packages = sorted({(owner[c][0], package_of(c)) for c in main_classes})
    for module, package in packages:
        rows.append(("package", module, short_package(package), len(package_in[(module, package)]),
                     len(package_out[(module, package)]), len(package_test_in[(module, package)])))
    for name in main_classes:
        rows.append(("class", owner[name][0], short_package(name), len(fan_in[name]),
                     len(fan_out[name]), len(test_in[name])))
    write_tsv("fan.tsv", COMMAND,
              ["level", "module", "name", "fan_in_main", "fan_out_main", "fan_in_test"], rows)

    with open(os.path.join(REPO, "main/src/test/resources/dependency-edges.json"), encoding="utf-8") as f:
        allowed = json.load(f)["allowed"]
    module_rows = []
    for module in sorted(set(allowed) | set(module_edges)):
        permitted = set(allowed.get(module, []))
        declared = declared_edges(module)
        used = module_edges.get(module, set())
        for target in sorted(permitted | declared | used):
            module_rows.append((module, target, "yes" if target in permitted else "NO",
                                "yes" if target in declared else "no",
                                "yes" if target in used else "no"))
    write_tsv("module-edges.tsv", COMMAND,
              ["module", "target", "allowed_in_json", "declared_in_gradle_main", "used_in_main_bytecode"],
              module_rows)


if __name__ == "__main__":
    main()
