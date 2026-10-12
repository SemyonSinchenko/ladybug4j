## Context

The repository currently contains only the roadmap (`openspec/`), concept
documents (`specifications/`), AGENTS.md, and the `ladybug/` native checkout as
a git submodule. There is no Gradle build, CI, licensing record, fixture
tooling, or Python harness yet. This change establishes all of that on a
greenfield tree, under the fixed decisions in `openspec/README.md` (Gradle
9.8.1, JDK 25, Arrow 19.0.0, Janino 3.1.12, ANTLR 4.13.2, x86-64 little-endian
Linux/POSIX, Ladybug tag `v0.21.1`, storage version 47, WTFPL 2).

## Goals / Non-Goals

**Goals:**

- A root Gradle multi-project build that later stages extend one subproject at
  a time, with one sanctioned place for JVM flags, toolchain, and dependency
  pins.
- Reproducibility: locked and checksum-verified dependencies, offline rebuilds,
  generated manifests committed and machine-checkable.
- Provenance for every copied artifact: grammar files, workload queries,
  license texts, benchmark data attribution.
- A passing feasibility spike that settles the Arrow/FFM/Vector API address
  and lifetime question before stage 05 designs buffers around it.
- Native-oracle tooling small enough to run in CI smoke minutes, with the heavy
  SF1/benchmark-scale work left to the maintainer's AWS runs.

**Non-Goals:**

- No query, storage, catalog, or execution behavior (stages 02+).
- No Maven publication to a remote repository; "publish the root distribution
  as `ladybug4j`" means the assembled distribution artifact name.
- No full SF1 database generation, benchmark matrix, or fuzzing budgets in
  local/CI runs; tooling supports them but does not run them by default.
- No Ladybug write paths, recovery, or checkpoint support in Java.
- No migration or compatibility shims; the tree is new.

## Decisions

### D1: Subprojects appear with their stages; stage 01 records the exception

`openspec/README.md` maps native `src/` names to Gradle subprojects. Creating
sixteen empty subprojects now would produce exactly the "dozens of empty
classes resembling a C++ tree" the project style forbids, and stage 02 (mirror
contracts) is where packages are born. Stage 01 therefore creates:

- the root build with wrapper, version catalog, and convention-plugin
  infrastructure;
- the subprojects this stage actually needs (the feasibility-spike module, the
  parser-sources home for copied grammar, and the benchmark harness packaging);
- a recorded build-only exception: subprojects are added in their roadmap
  stage, and the dependency direction rules apply from each stage onward.

Alternative considered: scaffold all modules now for symmetry. Rejected:
empty modules carry no behavior, would fail "keep changes focused", and would
need constant rework as stages land.

### D2: One Gradle entry point; convention plugins over copy-paste config

Kotlin DSL (`build.gradle.kts`) with `gradle/libs.versions.toml` as the single
version catalog. Shared configuration (JDK 25 toolchain, `--add-modules
jdk.incubator.vector` on compile/test/run, JUnit setup, licensing checks) lives
in a small set of convention plugins under `build-logic/`, applied explicitly
by each subproject. Rationale: the incubator-module flags must be identical in
four places (compile, test, generated-stage integration tests, production
launch); centralizing them is the whole point of the baseline. No buildSrc
(it pollutes the main classpath); no third-party plugin heavyweights.

### D3: Locking plus checksum verification, offline by default

Gradle dependency locking is enabled for every configuration, and
`gradle/verification-metadata.xml` pins artifact checksums. The documented
bootstrap is one online `./gradlew --write-locks` resolution; afterwards
builds run with `--offline`. A check fails the build if any version is dynamic
(`+`, `latest`, ranges). Python harness dependencies are pinned in a
requirements file with hashes, installed through the documented commands.

Alternative considered: only lockfiles, no checksums. Rejected: checksum
verification is what makes "identical artifacts" auditable, which the
compatibility claims in later stages lean on.

### D4: Vector API flags and startup diagnostics live in one module

A tiny launch-support module (inside the eventual `main` home, created in this
stage as part of the spike module set) validates at startup that
`jdk.incubator.vector` is present in the boot layer and that the platform is
supported, and fails with a named-requirement message before any query
processing. Distribution start scripts embed the incubator flag. The same
convention plugin supplies the flag to test and integration-test JVMs, so a
generated stage tested in CI sees the same module configuration as production.

### D5: Platform gate before any native file access

A single platform-validation step (architecture `x86_64`, `ByteOrder.nativeOrder() ==
LITTLE_ENDIAN`, Linux/POSIX) runs in the native-open path before the first file
system access and raises the stable unsupported-platform error. All later
native-reading stages call this gate; they never re-derive platform checks.

### D6: Licensing and attribution as committed files plus a check task

`LICENSE` (WTFPL 2 text) at root; `THIRD_PARTY_NOTICES.md` summarizing the
four external sources (Ladybug MIT, openCypher Apache-2.0, MIT benchmark
workload, LDBC/GDC CC BY 4.0) with pointers into `licenses/` where the
vendored full texts live. A Gradle check task (wired into CI) fails when a
required file is missing. Copied files carry provenance headers; no
SPDX-style tooling beyond that — the prototype needs auditable files, not a
compliance framework.

### D7: Grammar and workload vendored as committed copies with machine-readable provenance

Copied grammar sources from Ladybug `v0.21.1` are committed under the parser
sources directory; the 30-query corpus from one pinned
`prrao87/graph-benchmark-ldbc` revision is committed under the benchmark
harness with schema-generation inputs. Each has a provenance manifest (YAML)
recording upstream URL, revision/tag, source paths, SHA-256 checksums,
generated/source status, expected ordering (workload), required
syntax/operators/types (workload), and every local modification. A check task
recomputes checksums of the committed copies; re-verification against upstream
is a documented manual procedure because the build must not need the native
checkout. The native submodule stays as an oracle convenience; it is not a
build input.

### D8: Native fixture tooling is explicit, small-scale, and metadata-recording

Python scripts under the benchmark harness: clone the pinned tag (verifying
`v0.21.1` via git and the built binary's reported version), build with the
native build system, generate deterministic small checkpointed databases and
WAL fixtures through the native shell, and write a metadata manifest
(compiler, ABI, page size, vector registers, storage version, checksums).
Generated fixture databases below a size threshold are committed; anything
larger is regenerated on demand. Ladybug `v0.21.1` creates a random database
UUID in `DatabaseHeader::createInitialHeader`, with page checksums derived from
it, so independent native generations are not byte-identical. Reproducibility
therefore means identical generator statements and oracle-visible content plus
committed checksums for every database/WAL artifact; the manifest records the
raw-byte nondeterminism explicitly. Native binaries stay in a build cache and
are never committed or shipped with the distribution. Local runs use tiny
scale factors; SF1 remains an AWS-only task.

### D9: Oracle runner records raw output plus parsed structure

The runner executes recorded query scripts against a fixture database through
the native shell and writes JSON containing: the query, raw captured output,
result schema, values with null markers, errors, and ordering metadata. The
parser for shell output is version-pinned to `v0.21.1` formatting and kept
narrow; stages 06+ consume the parsed form, stage 19 extends the protocol.
Parsing failures are recorded as errors, never silently skipped, so a format
change surfaces loudly.

### D10: The feasibility spike establishes the sanctioned buffer adapter

One focused module contains the spike: allocate fixed-width buffers from an
Arrow allocator, and through a single adapter class obtain the base address
once per buffer and hand out bounded `MemorySegment` views sliced from it. The
spike proves, as tests: Vector API loads/stores through the view observe the
same bytes and base address; the adapter rejects access after the owner
closed; Arrow's allocator reports release only after the final lease closes;
and a Janino-compiled class (compiled in-test under the production flag set)
reads and writes the segment. Kernels and generated code see only
`MemorySegment`/vector types; the address extraction is isolated in the
adapter, which becomes the sanctioned boundary referenced by the AGENTS
memory rules. The spike records its outcome (accepted adapter mechanism,
flag set) in the build manifest area so stage 05 inherits a decided answer.

Forbidden avenues stay forbidden inside the spike as well as products:
`MemorySegment.ofAddress` from kernels, `ArrowBuf.memoryAddress()` and
internal Netty APIs outside the adapter.

### D11: Generated, committed, machine-readable build manifest

A Gradle task generates a JSON manifest: every pinned version (Gradle, JDK,
all dependencies), platform assumptions, compatibility levels (F0, W0, F1,
I0, F2-HASH, F2-ART, Q1), Ladybug source tag, grammar checksums, workload and
per-query checksums, schema revision, benchmark revision, and the spike
outcome. The manifest is committed; CI regenerates and diffs it, so hand edits
fail. CI also re-verifies grammar/workload checksums through the same task.

### D12: Standard commands are Gradle tasks; CI is one GitHub Actions workflow

Commands: `./gradlew build`, `./gradlew test` (unit), `./gradlew
integrationTest` (generated-stage/vector smoke), `./gradlew format` (spotless
or equivalent formatter config), `./gradlew compatibilityFixtures` (native
fixture tooling driver), `./gradlew differentialTest` (Python oracle
comparison driver), `./gradlew installShellDist` (shell distribution), and
`./gradlew benchmark` (guarded: refuses locally by default, documents the AWS
procedure). The workflow runs build + smoke suites (spike, vector launch,
ANTLR generation check, Janino helper access, attribution presence) on a
GitHub-hosted x86-64 Linux runner. Benchmarks and SF1 never run in CI.

## Risks / Trade-offs

- [Janino 3.1.12 may not emit class files for the newest JDK bytecode
  versions] → the spike compiles a real class under JDK 25 and fails loudly;
  if it cannot work, the spike documents the failure and the remedy is a
  reviewed dependency-update change before stage 17, not a silent fork.
- [Arrow 19 uses a Netty-based allocator; Unsafe and FFM interop on JDK 25 may
  warn or break] → the spike is the gate for exactly this; the adapter
  isolates the only address-extraction call, so a mechanism change touches one
  audited class.
- [`jdk.incubator.vector` is incubator API and may change between JDK
  releases] → flags and any kernel usage are centralized; the pinned JDK 25
  toolchain is part of the manifest, and JDK updates go through reviewed
  changes.
- [Native build of `v0.21.1` is fragile across toolchains] → fixture metadata
  records the exact compiler/ABI used; tooling verifies the tag and reported
  version; CI uses only committed small fixtures, never a native build.
- [Native shell output parsing is brittle] → raw output is captured verbatim
  alongside parsed fields; the parser is pinned to the tag; parse failures
  propagate as errors.
- [Committed fixture databases grow the repo] → only small deterministic
  fixtures are committed; a size check guards the threshold; larger fixtures
  are documented regeneration commands.
- [Offline requirement can surprise fresh clones] → README documents the
  one-time online bootstrap; the offline check is a separate opt-in task so
  the first build still works.
- [Committing a generated manifest invites drift] → CI regenerates and diffs
  it; hand edits fail exactly like other generated artifacts.

## Migration Plan

Greenfield stage inside an existing repository: the change adds root build,
CI, license, provenance, fixture, and harness files without touching
`ladybug/` or existing specifications. Rollback is reverting the change. The
`ladybug/` submodule pointer does not move. Later stages only add subprojects
and code; they must not rework the baseline's conventions without a reviewed
change.

## Open Questions

None blocking. Two deferrable items are recorded as policy rather than
questions: the Python dependency set grows only through the pinned
requirements file with a reviewed change, and the CI runner image is pinned by
tag in the workflow and upgraded deliberately.
