#!/usr/bin/env python3
"""Generate the machine-readable Ladybug4j build manifest.

Stdlib-only. Reads the version catalog, the Gradle wrapper properties, and the
provenance checksum sidecars; combines them with the fixed stage-01 decisions
into build-manifest.json at the repository root.

Usage:
    python3 tools/generate-build-manifest.py           # write build-manifest.json
    python3 tools/generate-build-manifest.py --check   # exit 1 if on-disk differs
"""

from __future__ import annotations

import hashlib
import json
import re
import sys
import tomllib
from pathlib import Path

REPO = Path(__file__).resolve().parent.parent
OUTPUT = REPO / "build-manifest.json"

COMPATIBILITY_LEVELS = {
    "F0": "format inspect: validate version-49 database headers, primitive serialization, page references, geometry",
    "W0": "WAL read: parse and validate a v0.22.1 WAL without mutating durable files; no replay/recovery",
    "F1": "benchmark read: catalog, node columns, CSR, visibility, and types required by the benchmark",
    "I0": "functional indexes: read-only primary/equality/range indexes with disclosed in-memory rebuilds",
    "F2-HASH": "native hash read: consume the supported native primary-hash index layout",
    "F2-ART": "native ART read: consume the supported native ART index layout",
    "Q1": "query read: execute the declared read-only Cypher subset against a clean database",
}

PLATFORM = {
    "os": "linux/POSIX",
    "architecture": "x86-64",
    "byte-order": "little-endian",
    "abi": "LP64",
    "storage-version": 49,
}

SPIKE_OUTCOME = {
    "status": "passing",
    "adapter": "common/src/main/java/io/github/semyonsinchenko/ladybug4j/common/memory/internal/ArrowSegments.java",
    "address-mechanism": (
        "ArrowBuf.memoryAddress() is called once inside the audited common.memory.internal "
        "package (ArrowSegments); each retained lease receives a bounded MemorySegment whose "
        "arena closes before its Arrow reference. Source and bytecode checks reject address "
        "extraction everywhere else, and generated code must not reference the package."
    ),
    "ownership": (
        "MemoryOwner/BufferLease in common.memory: owner close rejects new leases and releases "
        "the root reference; physical release waits for the final retained lease; scopes report "
        "escaped non-result leases"
    ),
    "acceptance-tests": [
        "spike/src/test/java/io/github/semyonsinchenko/ladybug4j/spike/ArrowSegmentAdapterTest.java",
        "spike/src/test/java/io/github/semyonsinchenko/ladybug4j/spike/ArrowInteropRoundTripTest.java",
        "spike/src/test/java/io/github/semyonsinchenko/ladybug4j/spike/ClassFileEmittedStageTest.java",
        "spike/src/test/java/io/github/semyonsinchenko/ladybug4j/spike/SanctionedBoundaryTest.java",
        "common/src/test/java/io/github/semyonsinchenko/ladybug4j/common/memory/",
        "common/src/test/java/io/github/semyonsinchenko/ladybug4j/common/vector/ArrowVectorViewTest.java",
    ],
    "production-flags": ["--add-modules", "jdk.incubator.vector"],
    "emitted-stages": "a stage emitted through the JDK ClassFile API as a hidden class operates on Arrow-backed segments under production flags",
}


def sha256(path: Path) -> str:
    return hashlib.sha256(path.read_bytes()).hexdigest()


def pinned_versions() -> dict:
    catalog = tomllib.loads((REPO / "gradle/libs.versions.toml").read_text())
    versions = catalog["versions"]
    wrapper = (REPO / "gradle/wrapper/gradle-wrapper.properties").read_text()
    gradle = re.search(r"gradle-([\d.]+)-", wrapper).group(1)
    return {
        "gradle": gradle,
        "jdk": 25,
        **dict(sorted(versions.items())),
        "python-harness": "stdlib-only",
    }


def grammar() -> dict:
    files = json.loads((REPO / "parser/provenance/checksums.json").read_text())["files"]
    rel = "parser/src/antlr4/Cypher.g4"
    upstream = re.search(
        r"^  sha256: ([0-9a-f]{64})",
        (REPO / "parser/provenance/grammar.yaml").read_text(),
        re.M,
    ).group(1)
    return {
        "path": rel,
        "sha256": files[rel],
        "upstream-sha256": upstream,
        "provenance": "parser/provenance/grammar.yaml",
        # Recorded by :parser:recordParserGeneration and re-verified by checkParserGeneration.
        "generated-sources": json.loads(
            (REPO / "parser/provenance/generated-sources.json").read_text()
        ),
    }


def workload() -> dict:
    sidecar = json.loads((REPO / "benchmark/harness/workload/checksums.json").read_text())
    queries = {k.rsplit("/", 1)[-1]: v for k, v in sidecar["files"].items() if "/queries/" in k}
    schema_gen = {k.rsplit("/", 1)[-1]: v for k, v in sidecar["files"].items() if "/schema-generation/" in k}
    schema_sha = schema_gen["schema.cypher"]
    return {
        "pin": sidecar["pin"],
        "benchmark-revision": sidecar["pin"],
        "schema-revision-sha256": schema_sha,
        "queries": queries,
        "schema-generation": schema_gen,
        "provenance": "benchmark/harness/workload/provenance.yaml",
    }


def index_fixtures() -> dict:
    manifest_path = REPO / "fixtures/native-v49/indexes/index-manifest.json"
    data = json.loads(manifest_path.read_text())
    capabilities_source = (
        REPO
        / "storage/src/main/java/io/github/semyonsinchenko/ladybug4j/storage/IndexCapabilities.java"
    ).read_text()
    native_hash = "NATIVE_HASH = true" in capabilities_source
    native_art = "NATIVE_ART = true" in capabilities_source
    claims = ["I0"] + (["F2-HASH"] if native_hash else []) + (["F2-ART"] if native_art else [])
    required = data["requiredCases"]
    if not all(required.values()):
        raise SystemExit("FAIL: index fixture matrix is incomplete; native claims cannot be made")
    return {
        "manifest": "fixtures/native-v49/indexes/index-manifest.json",
        "sha256": sha256(manifest_path),
        "requiredCases": required,
        "claimedCompatibility": claims,
    }


def support_matrix() -> dict:
    """The committed generated support matrix (written by :main:writeSupportMatrix)."""
    path = REPO / "support-matrix.json"
    if not path.is_file():
        print("FAIL: support-matrix.json is missing; run ./gradlew :main:writeSupportMatrix")
        raise SystemExit(1)
    return json.loads(path.read_text())


def runtime_dependencies() -> dict:
    """The committed runtime dependency allowlist and fat-jar size budget."""
    path = REPO / "runtime-dependencies.json"
    if not path.is_file():
        print("FAIL: runtime-dependencies.json is missing")
        raise SystemExit(1)
    allowlist = json.loads(path.read_text())
    return {
        "source": "runtime-dependencies.json",
        "fat-jar-budget-bytes": allowlist["fat-jar-budget-bytes"],
        "artifacts": allowlist["artifacts"],
    }


def python_package() -> dict:
    """The Python package's hash-locked lockfiles and its pinned runtime versions."""
    locks = ["python/requirements.lock", "python/requirements-dev.lock"]
    pins = {}
    for line in (REPO / locks[0]).read_text().splitlines():
        match = re.match(r"^([A-Za-z0-9._-]+)==(\S+)", line)
        if match:
            pins[match.group(1).lower()] = match.group(2)
    return {
        "source": "python/pyproject.toml",
        "lockfiles": {lock: sha256(REPO / lock) for lock in locks},
        "jpype1": pins["jpype1"],
        "pyarrow": pins["pyarrow"],
    }


def build_manifest() -> dict:
    return {
        "schema": "ladybug4j.build-manifest/1",
        "generated-by": "tools/generate-build-manifest.py",
        "pinned-versions": pinned_versions(),
        "platform": PLATFORM,
        "compatibility-levels": COMPATIBILITY_LEVELS,
        "native-target": {
            "repository": "https://github.com/LadybugDB/ladybug",
            "tag": "v0.22.1",
            "commit": "9e29cf5ef6b793a6d5684c57aa0d5330fd9dc928",
        },
        "grammar": grammar(),
        "workload": workload(),
        "spike": SPIKE_OUTCOME,
        "index-fixtures": index_fixtures(),
        "support-matrix": support_matrix(),
        "runtime-dependencies": runtime_dependencies(),
        "python-package": python_package(),
    }


def main(argv: list[str]) -> int:
    manifest = json.dumps(build_manifest(), indent=2) + "\n"
    if argv and argv[0] == "--check":
        if not OUTPUT.is_file():
            print("FAIL: build-manifest.json is missing; run the generateBuildManifest task")
            return 1
        if OUTPUT.read_text() != manifest:
            print("FAIL: build-manifest.json is stale or hand-edited; regenerate it")
            return 1
        print("build-manifest OK")
        return 0
    OUTPUT.write_text(manifest)
    print(f"wrote {OUTPUT.relative_to(REPO)}")
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
