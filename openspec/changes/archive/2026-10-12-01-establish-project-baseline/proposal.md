# Proposal

## Why

The prototype combines version-sensitive JDK APIs, copied grammar material, native binary fixtures, generated code, and third-party benchmark data. Reproducibility and attribution must be fixed before implementation or later results and compatibility claims will be unverifiable.

## What Changes

- Create a Gradle 9.8.1 multi-project build using the JDK 25 toolchain and group `io.github.semyonsinchenko`; publish the root distribution as `ladybug4j`.
- Pin and lock Apache Arrow Java 19.0.0, Janino 3.1.12, ANTLR 4.13.2, testing dependencies, and Python harness dependencies. Builds run offline after dependencies have been resolved once.
- Configure `jdk.incubator.vector` consistently for compile, test, generated-stage integration tests, and production launch. Fail startup with a clear diagnostic when mandatory module/platform requirements are absent.
- Support little-endian x86-64 Linux/POSIX initially. Validate architecture and byte order before opening a native file.
- License original Ladybug4j code under WTFPL version 2. Add `THIRD_PARTY_NOTICES.md` and vendored license texts for Ladybug MIT material, openCypher Apache-2.0 material, the MIT benchmark workload, and LDBC/GDC data attribution under CC BY 4.0.
- Copy, rather than link as a submodule, grammar inputs derived from Ladybug tag `v0.21.1`. Record upstream URL, tag, source paths, checksums, generated/source status, and every Java-target modification. The Java build must not require a Ladybug checkout.
- Vendor/derive the canonical 30-query workload from a pinned `prrao87/graph-benchmark-ldbc` revision. Record query IDs, exact text and checksums, expected ordering, required syntax/operators/types, schema-generation inputs, and every local change. Later stages consume this corpus; stage 20 does not introduce it.
- Add native fixture tooling that obtains/builds the exact `v0.21.1` tag, verifies the tag/version, creates clean checkpointed databases and WAL fixtures, and records compiler/ABI/page/vector/storage metadata. Native binaries are test/oracle tools, not Java runtime dependencies.
- Add a minimal machine-readable native-oracle runner for executing fixture/query scripts and capturing schemas, values, nulls, errors, and ordering metadata. Stage 19 extends this runner with the Java shell protocol and fuzzing.
- Add standard commands for build, unit/integration tests, formatting, compatibility fixtures, Python differential tests, shell distribution, and final benchmark.
- Emit a machine-readable build manifest containing every pinned version, platform assumption, compatibility level, source tag, grammar checksum, workload/query checksums, schema revision, and benchmark revision.
- Implement a small sanctioned-API feasibility spike proving Arrow-owned fixed-width buffers retain identical addresses through bounded `MemorySegment` views and Vector API load/store, release only after the final lease, and are visible to a Janino-compiled stage or versioned helper under production module flags. The spike must not use `MemorySegment.ofAddress`, `ArrowBuf.memoryAddress()`, or internal Netty APIs directly from kernels.
- Establish CI smoke coverage for build, the ownership/zero-copy spike, Vector API launch, ANTLR generation, Janino access to approved helper APIs, and attribution-file presence.

Acceptance requires a clean Linux x86-64 checkout to build and run smoke tests without the repository’s existing native submodule; the pinned workload/schema corpus and minimal native runner must be available to later stages; the Arrow/FFM/Vector address-and-lifetime spike must pass; and all produced artifacts must include the license/provenance manifest.

## Capabilities

### New Capabilities
- `project/baseline`: Reproducible toolchain, platform, licensing, provenance, native-oracle, and dependency foundation.

### Modified Capabilities
None.

## Impact

Creates root build, CI, license, provenance, fixture, and dependency infrastructure used by all later changes. It introduces no query or storage behavior.
