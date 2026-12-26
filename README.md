# Ladybug4j

A read-only Java library for databases written by Ladybug (LadybugDB) tag `v0.22.1`,
aiming at feature parity with the native read path. It comes with a companion Python
package that embeds the JVM, provides a terminal UI, and returns results as zero-copy
Arrow. Query-specific Vector API code generation is one execution backend. Each
kernel keeps its place only while measurements show it beats plain Java.

See `openspec/README.md` for the change order and invariants, `openspec/specs/` for the
binding requirements, and `support-matrix.json` for
exact, versioned capability claims. "Compatible" without a level is never claimed.

## Current state

- **Read path:** catalog, node columns (uncompressed, constant, bit-packed, and
  dictionary strings), CSR relationships, native INT64 primary HASH/ART indexes, and
  rebuilt STRING indexes.
- **Types:** INTERNAL_ID, BOOL, INT64, STRING, and DATE.
- **Queries:** single-part `MATCH … [WHERE] RETURN` with streaming operators,
  primary-key lookup, CSR extend, ID-keyed hash join, and semi masks. They run with
  morsel-driven workers through the `Database`/`Connection` API.
- **Codegen:** adjacent filters and projections run as Janino-compiled stages
  (Vector API blocks plus scalar islands), with scalar evaluators as the oracle.
- **Not yet supported:** aggregates, DISTINCT, ORDER BY, intersect, multi-part
  queries, most types, and WAL replay. These fail with stable diagnostics.
- **Coverage:** 6 of the 30 LDBC regression queries run end to end.
- **Python:** the `python/` package `ladybug4j` embeds the JVM through JPype and returns query results as zero-copy Arrow; the TUI is planned.

## Requirements

- Linux x86-64 (little-endian) — the only supported platform for now
- JDK 25 (toolchain; also used to run the Gradle daemon)
- Network access once for the first dependency resolution; afterwards builds
  run offline
- Python 3 (standard library only) for the benchmark harness
- The `ladybug/` oracle checkout is optional: the Java build never reads it

## Bootstrap (once)

```
./gradlew build --write-verification-metadata sha256   # first, online
./gradlew --write-locks                                # pin lockfiles (already committed)
python3 -m venv .venv
.venv/bin/python -m pip install --require-hashes -r benchmark/harness/requirements.txt
```

The Python harness is currently standard-library-only, so the hashed
requirements installation is intentionally empty. After this, builds run offline:

```
./gradlew build --offline
```

## Standard commands

| Activity | Command |
|---|---|
| Build + checks | `./gradlew build` |
| Unit tests | `./gradlew test` |
| Generated-stage/vector smoke | `./gradlew integrationTest` |
| Format Java sources | `./gradlew format` |
| Committed fixture verification | `./gradlew :benchmark:compatibilityFixtures` |
| Native oracle differential run | `./gradlew :benchmark:differentialTest` |
| Launcher distribution | `./gradlew installShellDist` (zip: `./gradlew assemble`) |
| Self-contained jar | `./gradlew :main:fatJar` → `main/build/libs/ladybug4j-<version>-all.jar`; run with `java --add-modules jdk.incubator.vector -jar <jar>` |
| Build manifest | `./gradlew generateBuildManifest` |
| Vendor the jar into the Python package | `./gradlew vendorPythonJar` → `python/src/ladybug4j/jars/` |
| Python package tests | `./gradlew pythonTest [-Ppython=<CPython 3.11+>]`; part of `check`, skipped with a message when no CPython 3.11+ is found |
| Python package wheel | `./gradlew pythonWheel` → `build/python/dist/ladybug4j-<version>-py3-none-any.whl` |
| JMH microbenchmarks | `./gradlew jmh -Ppreset=smoke [-Pinclude=<regex>] [-Pjfr=true]`; results in `build/perf/<timestamp>-jmh/` (`-Ppreset=full` is maintainer-run) |
| Single-query profile | `./gradlew :benchmark:profileQuery -Pdb=<path> -Pquery=<text\|@file> [-Pcodegen=interpreted\|eager\|tiered] [-Pwarmups=<n>]`; results in `build/perf/<timestamp>-profile/` |
| Full benchmark | maintainer-only (AWS); `./gradlew benchmark` explains and refuses |

Later changes and CI must use these commands instead of ad-hoc scripts.

## Launching

```
build/install/ladybug4j/bin/ladybug4j
```

Startup fails with a named-requirement diagnostic when
`jdk.incubator.vector` is missing or the platform is unsupported.

## Native fixtures and oracle tooling

The committed native fixtures (`benchmark/harness/fixtures/data/`) are tiny,
checksum-pinned single-file databases produced by the checksum-pinned
`lbug_cli-linux-x86_64` binary at tag `v0.22.1`. Ladybug embeds a random
database UUID, so independent generations are semantically reproducible but
not byte-identical; the manifest records this native-format fact. Regenerate
and verify them with:

```
./gradlew :benchmark:buildNative        # release binary (falls back to source)
./gradlew :benchmark:generateFixtures   # regenerate + determinism probe
./gradlew :benchmark:compatibilityFixtures
```

The native binary is a test/oracle tool only; it never ships with the
distribution and is never a Java runtime dependency. See
`benchmark/harness/README.md` for the oracle runner.

## Releases

Each GitHub release has these downloads:

- the self-contained jar
- the launcher distribution
- the Maven repository with every module and the BOM
- the Bolt server distribution
- the Python wheel
- one-file `ladybug4j-cli` and `ladybug4j-tui` executables for Linux x86-64 (glibc 2.28 or newer)

`SHA256SUMS` lists the checksum of every file.

## Contributing

Install the git hooks once with `pre-commit install`. They check for secrets
(gitleaks), whitespace, and file sizes. CI runs the same hooks, the format check,
and `check` split into parallel jobs.

## Licensing

Original code: your choice of the Apache License 2.0 (`LICENSE-APACHE`) or the
WTFPL version 2 (`LICENSE-WTFPL`); see `LICENSE`. Third-party material (Ladybug MIT,
openCypher Apache-2.0, MIT benchmark workload, LDBC/GDC CC BY 4.0 data) is
covered in `THIRD_PARTY_NOTICES.md` with vendored license texts under
`licenses/`.
