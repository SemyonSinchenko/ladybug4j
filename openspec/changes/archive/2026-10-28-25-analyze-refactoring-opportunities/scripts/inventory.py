"""Dead-code candidates, test location vs tested module, and unreferenced placeholders.

A dead-code candidate is a main type with no inbound edge from other main code, or one that
is not reachable from the entry points (public API, CLI mains, codegen runtime), which also
catches islands of main types that only reference each other.

Run after deps.py. Hand verdicts come from scripts/judgments/dead-code.tsv and
scripts/judgments/placeholders.tsv; like sites.py, the script fails when a candidate
has no verdict or a verdict names no candidate.
"""

import collections
import json
import os
import re

from shared import CHANGE_DIR, DATA, REPO, ROOT_PACKAGE_DOTS, short_package, write_tsv

COMMAND = "python3 scripts/inventory.py"
JUDGMENTS = os.path.join(CHANGE_DIR, "scripts", "judgments")
PUBLIC_API = {"main.Database", "main.Connection", "main.PreparedStatement", "main.QueryResult",
              "main.DatabaseOptions"}
TEST_SUFFIXES = ("Tests", "Test", "IT")
RUNTIME_PACKAGE = "codegen.runtime."
FIRST_CHANGE, LAST_CHANGE = 25, 83


def read_tsv(name, directory=DATA):
    with open(os.path.join(directory, name), encoding="utf-8") as source:
        lines = [line.rstrip("\n").split("\t") for line in source if not line.startswith("#") and line.strip()]
    header, rows = lines[0], lines[1:]
    return [dict(zip(header, row)) for row in rows]


def load_verdicts(name, key):
    path = os.path.join(JUDGMENTS, name)
    if not os.path.exists(path):
        return {}
    return {row[key]: row for row in read_tsv(name, JUDGMENTS)}


def check(name, candidates, verdicts):
    missing = sorted(set(candidates) - set(verdicts))
    stale = sorted(set(verdicts) - set(candidates))
    if missing or stale:
        raise SystemExit(f"{name}: missing verdicts {missing[:5]}, stale verdicts {stale[:5]}")


def has_main_method(module, name):
    path = os.path.join(REPO, module, "src", "main", "java", *name.split(".")) + ".java"
    if not os.path.exists(path):
        return False
    with open(path, encoding="utf-8") as source:
        return "static void main(String[]" in source.read()


def reachable_from_entry_points(edges, owners):
    """Main types reachable over main->main edges from the public API, CLI mains, and the
    codegen runtime package that generated Janino source imports."""
    graph = collections.defaultdict(set)
    for edge in edges:
        if edge["source_set"] == "main" and edge["target_source_set"] == "main":
            graph[edge["source"]].add(edge["target"])
    roots = [name for name, (module, source_set) in owners.items() if source_set == "main" and (
        short_package(name) in PUBLIC_API or short_package(name).startswith(RUNTIME_PACKAGE)
        or has_main_method(module, name))]
    seen = set()
    stack = list(roots)
    while stack:
        name = stack.pop()
        if name not in seen:
            seen.add(name)
            stack.extend(graph[name])
    return seen


def dead_code(edges, owners):
    inbound_main = collections.defaultdict(set)
    inbound_test = collections.defaultdict(set)
    for edge in edges:
        if edge["target_source_set"] != "main":
            continue
        bucket = inbound_main if edge["source_set"] == "main" else inbound_test
        bucket[edge["target"]].add(edge["source"])
    reachable = reachable_from_entry_points(edges, owners)
    candidates = {}
    for name, (module, source_set) in sorted(owners.items()):
        if source_set != "main" or short_package(name) in PUBLIC_API:
            continue
        if inbound_main[name] and name in reachable:
            continue
        if not inbound_main[name]:
            kind = "test-only-reachable" if inbound_test[name] else "unreferenced"
        else:
            kind = "unreachable-island"  # referenced only by other unreachable main types
        if has_main_method(module, name):
            kind += "+cli-entry"
        candidates[short_package(name)] = (module, kind, len(inbound_test[name]))
    verdicts = load_verdicts("dead-code.tsv", "type")
    check("dead-code.tsv", candidates, verdicts)
    rows = [(name, module, kind, tests, verdicts[name]["verdict"], verdicts[name]["evidence"])
            for name, (module, kind, tests) in sorted(candidates.items())]
    write_tsv("dead-code.tsv", COMMAND,
              ["type", "module", "reachability", "inbound_test_classes", "verdict", "evidence"], rows)


def test_location(edges, owners):
    simple_to_module = collections.defaultdict(set)
    for name, (module, source_set) in owners.items():
        if source_set == "main":
            simple_to_module[name.rsplit(".", 1)[-1]].add(module)
    references = collections.defaultdict(collections.Counter)
    api_users = set()
    for edge in edges:
        if edge["source_set"] == "test" and edge["target_source_set"] == "main":
            references[edge["source"]][edge["target_module"]] += 1
            if short_package(edge["target"]) in PUBLIC_API:
                api_users.add(edge["source"])
    rows = []
    for name, (module, source_set) in sorted(owners.items()):
        if source_set != "test":
            continue
        simple = name.rsplit(".", 1)[-1]
        stem = next((simple[:-len(s)] for s in TEST_SUFFIXES if simple.endswith(s) and len(simple) > len(s)), None)
        if stem is None:
            continue  # helpers and fixtures, not test classes
        name_modules = sorted(simple_to_module.get(stem, ()))
        counts = references[name]
        non_common = {m: c for m, c in counts.items() if m != "common"} or dict(counts)
        majority = max(sorted(non_common), key=lambda m: non_common[m]) if non_common else "-"
        tested = name_modules[0] if len(name_modules) == 1 else majority
        basis = "name-match" if len(name_modules) == 1 else "majority-of-references"
        uses_api = name in api_users
        if tested == module or tested == "-":
            flag = "ok"
        elif module == "main" and uses_api and basis != "name-match":
            flag = "end-to-end-via-api"
        else:
            flag = "MISMATCH"
        modules_referenced = ",".join(f"{m}:{c}" for m, c in sorted(counts.items()))
        rows.append((short_package(name), module, tested, basis, "yes" if uses_api else "no",
                     modules_referenced or "-", flag))
    write_tsv("test-location.tsv", COMMAND,
              ["test_class", "test_module", "tested_module", "basis", "uses_public_api",
               "main_classes_referenced_per_module", "flag"], rows)


def proposal_texts():
    texts = {}
    base = os.path.join(REPO, "openspec", "changes")
    for entry in sorted(os.listdir(base)):
        match = re.match(r"(\d+)-", entry)
        if not match or not FIRST_CHANGE <= int(match.group(1)) <= LAST_CHANGE:
            continue
        parts = []
        for directory, _, names in os.walk(os.path.join(base, entry)):
            for name in sorted(names):
                if name.endswith(".md"):
                    with open(os.path.join(directory, name), encoding="utf-8") as source:
                        parts.append(source.read().lower())
        texts[entry] = "\n".join(parts)
    return texts


def placeholders():
    with open(os.path.join(REPO, "support-matrix.json"), encoding="utf-8") as source:
        contracts = json.load(source)["contracts"]
    entries = [(c["area"], c["contract"]) for c in contracts if c["status"] == "PLACEHOLDER"]
    verdicts = load_verdicts("placeholders.tsv", "contract")
    keys = {f"{area}.{contract}" for area, contract in entries}
    check("placeholders.tsv", keys, verdicts)
    texts = proposal_texts()
    rows = []
    for area, contract in entries:
        verdict = verdicts[f"{area}.{contract}"]
        pattern = re.compile(verdict["keywords"], re.IGNORECASE)
        hits = [change.split("-", 1)[0] for change, text in texts.items() if pattern.search(text)]
        rows.append((f"{area}.{contract}", verdict["keywords"], ",".join(hits) or "-",
                     verdict["owning_change"], verdict["note"]))
    columns = ["placeholder", "keyword_regex", "proposals_matching", "owning_change", "note"]
    write_tsv("placeholders-all.tsv", COMMAND, columns, rows)
    write_tsv("placeholders-unreferenced.tsv", COMMAND, columns, [row for row in rows if row[3] == "-"])


def main():
    edges = read_tsv("class-edges.tsv")
    owners = {}
    for edge in edges:
        owners[edge["source"]] = (edge["source_module"], edge["source_set"])
        owners[edge["target"]] = (edge["target_module"], edge["target_source_set"])
    for row in read_tsv("types.tsv"):
        name = row["type"]
        if row["nesting"] == "top" and name.startswith(ROOT_PACKAGE_DOTS):
            owners.setdefault(name, (row["module"], row["source_set"]))
    test_location(edges, owners)
    dead_code(edges, owners)
    placeholders()


if __name__ == "__main__":
    main()
