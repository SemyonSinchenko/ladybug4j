"""Type facts from bytecode (`javap -v -p -c`) and interfaces with exactly one implementation.

Writes data/types.tsv and data/single-impl-interfaces.tsv. A lambda or method reference
counts as an implementation of the functional interface its invokedynamic call site
returns; an anonymous class counts through its `implements` clause.
"""

import collections
import os
import re

from shared import JDK_BIN, MODULES, ROOT_PACKAGE, classes_dir, run, write_tsv

COMMAND = "python3 scripts/type_facts.py"
SOURCE_SETS = ["main", "testFixtures", "test", "jmh"]
INNER_RE = re.compile(r"^\s+(?P<flags>[a-z ]*?)\s*#\d+(?:= #\d+ of #\d+)?;\s+// (?:(?P<simple>\S+)=)?class (?P<inner>\S+)")
INDY_RE = re.compile(r"invokedynamic\s+#\d+,\s+0\s+// InvokeDynamic #\d+:(?P<method>[^:]+):\([^)]*\)L(?P<type>[^;]+);")


def strip_generics(text):
    depth = 0
    out = []
    for ch in text:
        if ch == "<":
            depth += 1
        elif ch == ">":
            depth -= 1
        elif depth == 0:
            out.append(ch)
    return "".join(out)


def parse_declaration(line):
    declaration = strip_generics(line.strip())
    supertype = None
    interfaces = []
    match = re.search(r" extends (.+?)(?: implements |$)", declaration)
    if match:
        supertype = match.group(1).strip()
    match = re.search(r" implements (.+)$", declaration)
    if match:
        interfaces = [name.strip() for name in match.group(1).split(",")]
    if " interface " in f" {declaration} " and supertype:
        # an interface lists its super-interfaces after `extends`
        interfaces = [name.strip() for name in supertype.split(",")]
        supertype = None
    return supertype, interfaces


def parse_block(lines):
    info = {
        "name": None, "flags": "", "declaration": "", "super": None, "interfaces": [],
        "permitted": [], "record": False, "inner_flags": None, "anonymous": False,
        "local": False, "lambdas": [],
    }
    section = None
    for index, line in enumerate(lines):
        if info["name"] is None and line.startswith("  this_class:"):
            info["name"] = line.split("// ", 1)[1].strip().replace("/", ".")
        elif line.startswith("  flags:") and not info["flags"]:
            info["flags"] = line
        elif index > 0 and not info["declaration"] and lines[index + 1:index + 2] and \
                lines[index + 1].startswith("  minor version"):
            info["declaration"] = line
        if not line.startswith(" "):
            section = line.rstrip(":") if line.endswith(":") else None
            if line.startswith("Record:"):
                info["record"] = True
            continue
        if section == "PermittedSubclasses" and line.startswith("  ") and not line.startswith("   "):
            info["permitted"].append(line.strip().replace("/", "."))
        elif section == "InnerClasses":
            match = INNER_RE.match(line)
            if match and info["name"] and match.group("inner").replace("/", ".") == info["name"]:
                info["inner_flags"] = match.group("flags").split()
                if match.group("simple") is None:
                    info["anonymous"] = " of #" not in line
                    info["local"] = False
                elif " of #" not in line:
                    info["local"] = True
        match = INDY_RE.search(line)
        if match:
            info["lambdas"].append(match.group("type").replace("/", "."))
    info["super"], info["interfaces"] = parse_declaration(info["declaration"])
    return info


def classify(info):
    flags = info["flags"]
    if "ACC_ANNOTATION" in flags:
        kind = "annotation"
    elif "ACC_INTERFACE" in flags:
        kind = "interface"
    elif "ACC_ENUM" in flags or info["super"] == "java.lang.Enum":
        kind = "enum"
    elif info["record"]:
        kind = "record"
    elif "ACC_ABSTRACT" in flags:
        kind = "abstract-class"
    else:
        kind = "class"
    nesting = "top"
    if "ACC_SYNTHETIC" in flags:
        nesting = "synthetic"  # javac switch-map holder, not source code
    elif info["anonymous"]:
        nesting = "anonymous"
    elif info["local"]:
        nesting = "local"
    elif "$" in info["name"].rsplit(".", 1)[-1]:
        nesting = "nested"
    if info["inner_flags"] is not None:
        source_flags = info["inner_flags"]
        visibility = next((f for f in ("public", "protected", "private") if f in source_flags), "package")
        if nesting in ("anonymous", "synthetic"):
            visibility = nesting
    else:
        visibility = "public" if "ACC_PUBLIC" in flags else "package"
    sealed = "sealed" if info["permitted"] else ("final" if "ACC_FINAL" in flags else "open")
    if kind in ("enum", "record") and sealed == "final":
        sealed = "final"
    return kind, nesting, visibility, sealed


def javap_blocks(class_files):
    blocks = []
    for start in range(0, len(class_files), 150):
        chunk = class_files[start:start + 150]
        output = run([os.path.join(JDK_BIN, "javap"), "-v", "-p", "-c", *chunk], timeout=600)
        current = []
        for line in output.split("\n"):
            if line.startswith("Classfile "):
                if current:
                    blocks.append(current)
                current = []
            current.append(line)
        if current:
            blocks.append(current)
    return blocks


def collect():
    types = []
    for module in MODULES:
        for source_set in SOURCE_SETS:
            base = classes_dir(module, source_set)
            if not os.path.isdir(base):
                continue
            files = sorted(
                os.path.join(directory, name)
                for directory, _, names in os.walk(base)
                for name in names if name.endswith(".class") and name != "module-info.class"
            )
            if not files:
                continue
            for block in javap_blocks(files):
                info = parse_block(block)
                if info["name"] is None:
                    continue
                info["module"] = module
                info["source_set"] = source_set
                types.append(info)
    return types


def project(name):
    return name.startswith(ROOT_PACKAGE.replace("/", "."))


def main():
    types = collect()
    rows = []
    by_name = {}
    for info in types:
        kind, nesting, visibility, sealed = classify(info)
        info.update(kind=kind, nesting=nesting, visibility=visibility, sealed=sealed)
        by_name[info["name"]] = info
        rows.append((
            info["module"], info["source_set"], info["name"], kind, nesting, visibility, sealed,
            info["super"] or "-", ",".join(info["interfaces"]) or "-",
            ",".join(p.rsplit(".", 1)[-1] for p in info["permitted"]) or "-",
        ))
    rows.sort()
    write_tsv("types.tsv", COMMAND,
              ["module", "source_set", "type", "kind", "nesting", "visibility", "sealed",
               "superclass", "interfaces", "permitted"], rows)

    implementations = collections.defaultdict(lambda: {"main": [], "test": []})

    def side(source_set):
        return "main" if source_set == "main" else "test"

    def ancestors(name, seen):
        info = by_name.get(name)
        if info is None or name in seen:
            return
        seen.add(name)
        for interface in info["interfaces"]:
            yield interface
            yield from ancestors(interface, seen)
        if info["super"]:
            yield from ancestors(info["super"], seen)

    for info in types:
        if info["kind"] == "interface":
            continue
        label = info["name"] if info["nesting"] != "anonymous" else info["name"] + " (anonymous)"
        if info["kind"] == "abstract-class":
            continue
        for interface in set(ancestors(info["name"], set())):
            if project(interface):
                implementations[interface][side(info["source_set"])].append(label)
        for lambda_type in info["lambdas"]:
            if project(lambda_type) and by_name.get(lambda_type, {}).get("kind") == "interface":
                implementations[lambda_type][side(info["source_set"])].append(info["name"] + " (lambda)")
    single = []
    for info in types:
        if info["kind"] != "interface" or info["source_set"] != "main":
            continue
        found = implementations.get(info["name"], {"main": [], "test": []})
        main_impls = sorted(set(found["main"]))
        lambda_sites = sum(1 for item in found["main"] if item.endswith("(lambda)"))
        class_impls = sum(1 for item in main_impls if not item.endswith("(lambda)"))
        if class_impls + lambda_sites == 1:
            test_impls = sorted(set(found["test"]))
            single.append((
                info["module"], info["name"], info["sealed"], main_impls[0],
                len(test_impls), ";".join(test_impls) or "-",
            ))
    single.sort()
    write_tsv("single-impl-interfaces.tsv", COMMAND,
              ["module", "interface", "sealed", "main_implementation", "test_implementation_count",
               "test_implementations"], single)


if __name__ == "__main__":
    main()
