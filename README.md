# Ladybug4j

A research prototype: a read-only Java reimplementation of selected Ladybug
(LadybugDB) behavior, plus an experiment in query-specific Vector API code
generation. The first acceptance target is the 30-query LDBC workload reading
a database produced by Ladybug tag `v0.21.1`. See
`openspec/README.md` for the normative roadmap and
`openspec/changes/` for the ordered stage proposals.

## Current state

Read-only queries of streaming operators, inner hash joins on node internal
IDs, and node-key semi masks execute end to end through the `Database` and
`Connection` API. Adjacent filters and projections that evaluate expressions run as
query-specific generated Java stages (Janino-compiled, Vector API blocks with
scalar islands) by default, with the scalar evaluators as semantic oracle and
fallback;
`DatabaseOptions.withCodegen` selects interpreted, eager, or tiered
compilation and verification mode, and `PreparedStatement.explainCodegen()`
reports what each region runs. Aggregates, ordering, and the other deferred
operators fail at mapping with stable diagnostics. `support-matrix.json` lists
the exact compatibility claims; only local smoke measurements exist.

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
| Build manifest | `./gradlew generateBuildManifest` |
| Full benchmark | maintainer-only (AWS); `./gradlew benchmark` explains and refuses |

Later stages and CI must use these commands instead of ad-hoc scripts.

## Launching

```
build/install/ladybug4j/bin/ladybug4j
```

Startup fails with a named-requirement diagnostic when
`jdk.incubator.vector` is missing or the platform is unsupported.

## Native fixtures and oracle tooling

The committed native fixtures (`benchmark/harness/fixtures/data/`) are tiny,
checksum-pinned single-file databases produced by the checksum-pinned
`lbug_cli-linux-x86_64` binary at tag `v0.21.1`. Ladybug embeds a random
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

## Licensing

Original code: WTFPL version 2 (`LICENSE`). Third-party material (Ladybug MIT,
openCypher Apache-2.0, MIT benchmark workload, LDBC/GDC CC BY 4.0 data) is
covered in `THIRD_PARTY_NOTICES.md` with vendored license texts under
`licenses/`.
