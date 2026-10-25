#!/usr/bin/env python3
"""Verify provenance-managed copies against their recorded checksums.

Stdlib-only. Every provenance manifest (human-readable YAML) has a generated
checksums.json sidecar that this script can check quickly and exactly:
files recorded there must exist and hash-match.

Usage:
    python3 tools/verify-provenance.py                # verify all sidecars
    python3 tools/verify-provenance.py --generate     # regenerate sidecars
"""

from __future__ import annotations

import hashlib
import json
import sys
from pathlib import Path

REPO = Path(__file__).resolve().parent.parent
SIDECARS = [
    REPO / "parser/provenance/checksums.json",
    REPO / "benchmark/harness/workload/checksums.json",
]


def sha256(path: Path) -> str:
    return hashlib.sha256(path.read_bytes()).hexdigest()


def generate() -> int:
    """Rewrite each sidecar from the files it governs.

    Only provenance-owned paths are governed: the copied grammar, the workload
    queries, and the vendored schema-generation inputs. Editing other files
    never changes these manifests.
    """
    rewritten = 0
    for sidecar in SIDECARS:
        data = json.loads(sidecar.read_text())
        files = {}
        for rel in data["files"]:
            p = REPO / rel
            if not p.is_file():
                print(f"error: governed file missing during generation: {rel}")
                return 1
            files[rel] = sha256(p)
        data["files"] = dict(sorted(files.items()))
        sidecar.write_text(json.dumps(data, indent=2) + "\n")
        rewritten += 1
    print(f"regenerated {rewritten} sidecars")
    return 0


GOVERNED_PATTERNS = [
    "parser/src/antlr4/*.g4",
    "benchmark/harness/workload/queries/*.cypher",
    "benchmark/harness/workload/schema-generation/*",
]


def governed_files() -> set[str]:
    import glob

    found: set[str] = set()
    for pattern in GOVERNED_PATTERNS:
        for p in glob.glob(str(REPO / pattern)):
            path = Path(p)
            if path.is_file():
                found.add(str(path.relative_to(REPO)))
    return found


GRAMMAR_MANIFEST = REPO / "parser/provenance/grammar.yaml"


def verify_grammar_manifest() -> list[str]:
    """Check the human-readable grammar manifest without a YAML dependency.

    The `copied` entry must record the committed grammar's checksum, and every
    logged Java-target modification must carry an id, a reason, and a change.
    """
    import re

    text = GRAMMAR_MANIFEST.read_text()
    problems = []
    copied = text.split("\ncopied:\n", 1)
    if len(copied) != 2:
        return ["grammar.yaml has no copied section"]
    body = copied[1]
    path = re.search(r"^  - path: (\S+)$", body, re.MULTILINE)
    recorded = re.search(r"^    sha256: ([0-9a-f]{64})$", body, re.MULTILINE)
    if not path or not recorded:
        return ["grammar.yaml copied entry lacks path or sha256"]
    grammar = REPO / path.group(1)
    if not grammar.is_file():
        problems.append(f"grammar.yaml names missing grammar {path.group(1)}")
    elif sha256(grammar) != recorded.group(1):
        problems.append(
            f"grammar.yaml sha256 {recorded.group(1)} != committed {path.group(1)} {sha256(grammar)}"
        )
    modifications = body.split("    java-target-modifications:\n", 1)
    if len(modifications) != 2:
        return problems + ["grammar.yaml lists no java-target-modifications"]
    entries = re.split(r"^      - ", modifications[1].split("\n    unmodified-notes:", 1)[0], flags=re.MULTILINE)
    entries = [entry for entry in entries if entry.strip()]
    if not entries:
        problems.append("grammar.yaml lists no java-target-modifications")
    for entry in entries:
        identifier = re.match(r"id: (\S+)", entry)
        name = identifier.group(1) if identifier else "<missing id>"
        for field in ("reason", "change"):
            if not re.search(rf"^\s+{field}: \S", entry, re.MULTILINE):
                problems.append(f"grammar modification {name} has no {field}")
    return problems


def verify() -> int:
    failures = 0
    checked = 0
    for problem in verify_grammar_manifest():
        print(f"FAIL {problem}")
        failures += 1
    checked += 1
    for sidecar in SIDECARS:
        data = json.loads(sidecar.read_text())
        for rel, expected in sorted(data["files"].items()):
            p = REPO / rel
            checked += 1
            if not p.is_file():
                print(f"FAIL {rel}: missing")
                failures += 1
                continue
            actual = sha256(p)
            if actual != expected:
                print(f"FAIL {rel}: sha256 {actual} != recorded {expected}")
                failures += 1
    recorded = set()
    for sidecar in SIDECARS:
        recorded |= set(json.loads(sidecar.read_text())["files"])
    unlisted = governed_files() - recorded
    for rel in sorted(unlisted):
        print(f"FAIL {rel}: governed file is not listed in any provenance sidecar")
        failures += 1
        checked += 1
    if failures:
        print(f"{failures} of {checked} provenance checks failed")
        return 1
    print(f"provenance OK: {checked} files match their recorded checksums")
    return 0


def main(argv: list[str]) -> int:
    if argv and argv[0] == "--generate":
        return generate()
    return verify()


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
