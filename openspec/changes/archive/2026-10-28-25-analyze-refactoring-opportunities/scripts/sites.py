"""Source sites that need a hand judgment: `default` labels, enum/sealed if-chains, and
`Optional`/`StringBuilder`/`synchronized` uses in main code.

The script finds the sites mechanically and joins each one with its hand judgment
from scripts/judgments/<name>.tsv (keyed by `file:line`). It fails when a site has no
judgment or a judgment names no site, so the data files always cover every site.

  python3 scripts/sites.py              # write data/defaults.tsv and data/hot-path-sites.tsv
  python3 scripts/sites.py --skeleton   # print judgment templates for unjudged sites
"""

import os
import re
import sys

from shared import CHANGE_DIR, main_sources, rel, write_tsv

COMMAND = "python3 scripts/sites.py"
JUDGMENTS = os.path.join(CHANGE_DIR, "scripts", "judgments")

DEFAULT_RE = re.compile(r"default ->|default:")
HOT_RE = re.compile(r"\bOptional\b|\bStringBuilder\b|\bsynchronized\b")
IMPORT_RE = re.compile(r"^import ")
CONDITION_RE = re.compile(
    r"^\s*(?:\}\s*else\s+)?if\s*\(\s*!?\s*\(?\s*(?P<subject>[\w.()]+?)\s*"
    r"(?:==\s*(?P<constant>[A-Z]\w*\.[A-Z][A-Z0-9_]*)\b|instanceof\s+(?P<type>[A-Z][\w.]*))")
MEMBER_RE = re.compile(
    r"^\s{2,6}(?!return\b|if\b|for\b|while\b|switch\b|new\b|catch\b|else\b|try\b|throw\b|case\b|yield\b)"
    r"(?:(?:public|private|protected|static|final|abstract|synchronized|default|sealed|non-sealed)\s+)*"
    r"(?:<[^>]+>\s+)?[\w.<>\[\], ?]+\s+(?P<name>[a-z]\w*)\s*\(")
KEYWORDS = {"if", "for", "while", "switch", "catch", "synchronized", "return", "new", "throw", "yield",
            "assert", "else", "case", "try"}
TYPE_RE = re.compile(r"\b(?:class|record|enum|interface)\s+(?P<name>[A-Z]\w*)")


def enclosing_member(lines, index):
    for back in range(index, -1, -1):
        match = MEMBER_RE.match(lines[back])
        if match and not lines[back].rstrip().endswith(";") and match.group("name") not in KEYWORDS \
                and "=" not in lines[back].split("(", 1)[0]:
            return match.group("name")
        match = TYPE_RE.search(lines[back])
        if match and not lines[back].lstrip().startswith(("//", "*")):
            return "<" + match.group("name") + ">"
    return "-"


def switch_header(lines, index):
    """The `switch (...)` line whose block encloses a default label, found by brace depth."""
    depth = 0
    for back in range(index - 1, -1, -1):
        line = re.sub(r'"(?:[^"\\]|\\.)*"|\'(?:[^\'\\]|\\.)*\'', "", lines[back].split("//", 1)[0])
        depth += line.count("}") - line.count("{")
        if depth < 0:
            if re.search(r"\bswitch\s*\(", line):
                return back
            depth = 0 if re.search(r"\bswitch\b", line) else depth
            if depth < 0 and not re.search(r"\bswitch\b", line):
                # a block opened above the label that is not a switch: keep climbing
                depth = -1
                return switch_header_from(lines, back)
    return None


def switch_header_from(lines, index):
    """Continues the climb above a non-switch block (e.g. a `case X -> {` arm)."""
    depth = 0
    for back in range(index - 1, -1, -1):
        line = re.sub(r'"(?:[^"\\]|\\.)*"', "", lines[back].split("//", 1)[0])
        depth += line.count("}") - line.count("{")
        if depth < 0:
            if re.search(r"\bswitch\s*\(", line):
                return back
            depth = 0
    return None


def switch_facts(lines, index):
    header = switch_header(lines, index)
    if header is None:
        return "-", "-", "-", "-"
    line = lines[header]
    before, _, after = line.partition("switch")
    subject = after.strip()
    match = re.match(r"\s*\((.*)\)\s*\{?\s*$", after)
    if match:
        subject = match.group(1).strip()
    kind = "expression" if re.search(r"(=|return|yield|->|\()\s*$", before.strip() + " ") or \
        before.strip().endswith(("=", "return", "yield", "->", "(", ",")) else "statement"
    label = lines[index].strip()
    action = "-"
    body = label.split("->", 1)[1].strip() if "->" in label else lines[index + 1].strip()
    if body.startswith("throw") or "throw " in body or body.startswith("{") and \
            "throw" in lines[index + 1]:
        action = "throw"
    elif body.startswith("{"):
        follow = lines[index + 1].strip()
        action = "throw" if follow.startswith("throw") else "block"
    elif body.startswith(("return", "yield")) or ("->" in label and body):
        action = "value"
    elif body.startswith(("break", "continue")) or body == "":
        action = "fall-through"
    else:
        action = "statements"
    return kind, subject, action, header + 1


def manual_chains():
    """Chains the line heuristic misses (multi-line conditions, `&&` guards), found by hand."""
    path = os.path.join(JUDGMENTS, "manual-chains.tsv")
    chains = []
    if not os.path.exists(path):
        return chains
    with open(path, encoding="utf-8") as source:
        for line in source:
            if line.startswith("#") or not line.strip() or line.startswith("key\t"):
                continue
            key, module, member, branches, subject, span = line.rstrip("\n").split("\t")
            chains.append({
                "key": key, "module": module, "site": "if-chain/manual", "member": member,
                "switch_kind": f"{branches} branches", "subject": subject, "default_action": "-",
                "header_line": span,
            })
    return chains


def find_default_sites():
    sites = manual_chains()
    for module, path in main_sources():
        with open(path, encoding="utf-8") as source:
            lines = source.read().split("\n")
        for index, line in enumerate(lines):
            if DEFAULT_RE.search(line):
                kind, subject, action, header = switch_facts(lines, index)
                sites.append({
                    "key": f"{rel(path)}:{index + 1}", "module": module, "site": "default",
                    "member": enclosing_member(lines, index), "switch_kind": kind,
                    "subject": subject, "default_action": action, "header_line": header,
                })
        sites.extend(find_chains(module, path, lines))
    return sorted(sites, key=lambda site: (site["key"].split(":")[0], int(site["key"].split(":")[1])))


def find_chains(module, path, lines):
    """if/else-if chains, and runs of sibling ifs, with >= 3 branches over one subject."""
    chains = []
    index = 0
    while index < len(lines):
        match = CONDITION_RE.match(lines[index])
        if not match or re.match(r"^\s*\}\s*else", lines[index]):
            index += 1
            continue
        indent = len(lines[index]) - len(lines[index].lstrip())
        subject = match.group("subject")
        branches = [(index, match)]
        cursor = index + 1
        while cursor < len(lines):
            line = lines[cursor]
            line_indent = len(line) - len(line.lstrip())
            next_match = CONDITION_RE.match(line)
            if next_match and line_indent == indent and next_match.group("subject") == subject:
                branches.append((cursor, next_match))
            elif line_indent < indent and line.strip():
                break
            elif line_indent == indent and line.strip() and not line.strip().startswith(
                    ("}", "//", "return", "throw")) and not next_match:
                break
            cursor += 1
        if len(branches) >= 3:
            last = branches[-1][0]
            labels = [m.group("constant") or ("instanceof " + m.group("type")) for _, m in branches]
            shape = "else-if" if any(re.match(r"^\s*\}\s*else", lines[i]) for i, _ in branches[1:]) \
                else "sibling-if"
            chains.append({
                "key": f"{rel(path)}:{index + 1}", "module": module, "site": f"if-chain/{shape}",
                "member": enclosing_member(lines, index), "switch_kind": f"{len(branches)} branches",
                "subject": subject + " ~ " + ",".join(labels), "default_action": "-",
                "header_line": f"{index + 1}-{last + 1}",
            })
            index = last + 1
        else:
            index += 1
    return chains


def find_hot_sites():
    sites = []
    for module, path in main_sources():
        with open(path, encoding="utf-8") as source:
            lines = source.read().split("\n")
        for index, line in enumerate(lines):
            if HOT_RE.search(line) and not IMPORT_RE.match(line):
                tokens = sorted(set(HOT_RE.findall(line)))
                sites.append({
                    "key": f"{rel(path)}:{index + 1}", "module": module, "token": "+".join(tokens),
                    "member": enclosing_member(lines, index), "snippet": line.strip()[:110],
                })
    return sites


def load_judgments(name, columns):
    path = os.path.join(JUDGMENTS, name)
    judgments = {}
    if not os.path.exists(path):
        return judgments
    with open(path, encoding="utf-8") as source:
        for line in source:
            if line.startswith("#") or not line.strip():
                continue
            cells = line.rstrip("\n").split("\t")
            if cells[0] == "key":
                continue
            if len(cells) != len(columns) + 1:
                raise SystemExit(f"{name}: expected {len(columns) + 1} columns: {line!r}")
            judgments[cells[0]] = cells[1:]
    return judgments


def join(name, sites, columns):
    judgments = load_judgments(name, columns)
    keys = {site["key"] for site in sites}
    missing = [site["key"] for site in sites if site["key"] not in judgments]
    stale = sorted(set(judgments) - keys)
    return judgments, missing, stale


DEFAULT_JUDGMENT = ["subject_type", "domain", "classification", "contract_table", "change_30_action"]
HOT_JUDGMENT = ["classification", "call_chain", "ref"]


def main():
    skeleton = "--skeleton" in sys.argv
    defaults = find_default_sites()
    hot = find_hot_sites()
    problems = []
    for name, sites, judgment_columns in (
            ("defaults.tsv", defaults, DEFAULT_JUDGMENT),
            ("hot-path-sites.tsv", hot, HOT_JUDGMENT)):
        judgments, missing, stale = join(name, sites, judgment_columns)
        if skeleton:
            print(f"## {name}: {len(missing)} unjudged")
            for site in sites:
                if site["key"] in missing:
                    print("\t".join([site["key"], *(str(v) for k, v in site.items() if k != "key")]))
            continue
        if missing or stale:
            problems.append(f"{name}: {len(missing)} sites without judgment, {len(stale)} stale judgments "
                            f"(first: {(missing or stale)[0]})")
            continue
        if name == "defaults.tsv":
            columns = ["site", "module", "kind", "member", "switch_kind", "subject", "default_action",
                       "header_or_span", *DEFAULT_JUDGMENT]
            rows = [(s["key"], s["module"], s["site"], s["member"], s["switch_kind"], s["subject"],
                     s["default_action"], s["header_line"], *judgments[s["key"]]) for s in sites]
        else:
            columns = ["site", "module", "token", "member", "snippet", *HOT_JUDGMENT]
            rows = [(s["key"], s["module"], s["token"], s["member"], s["snippet"], *judgments[s["key"]])
                    for s in sites]
        write_tsv(name, COMMAND, columns, rows)
    if problems:
        raise SystemExit("\n".join(problems))


if __name__ == "__main__":
    main()
