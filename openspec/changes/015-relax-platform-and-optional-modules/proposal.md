# Proposal

Depends on: 014-add-public-api-and-jpms-modules.

Status: draft stub from the 2026-12-11 reset; scope to be designed.

## Why

A small jar and no native code are core selling points of the new thesis (maintainer decision 1),
but the honest claim today is narrower (jar audit, 2026-12-10, HEAD 4452e6b1):

- `PlatformSupport` (`common/.../PlatformSupport.java:23-32`) refuses everything but Linux on amd64
  (changes 01 D5, 39 D4). The only real requirement is a little-endian LP64 file layout.
- Storage reads use FFM downcalls into libc (`storage/.../NativeFile.java:269-290`: `open`, `pread`,
  `lseek`, `fcntl`, `close`): POSIX only. Change 35.1 rejected `FileChannel` by reasoning (seek and
  read serialize; hand-off cost); it was never measured.
- `jdk.incubator.vector` is mandatory (`StartupValidator`), and `--add-modules` cannot go into a jar
  manifest. Only 4 main files use the Vector API, and scalar kernels are complete.
- `arrow-c-data` ships JNI libraries for 5 platforms, loaded by `ArrowExport.java:1221` on the
  Python export path (`main/client-session` "Internal and JNI-load failures are diagnosable").
- Arrow, Jackson and SLF4J are about 4.3 MB of the 12.7 MB fat jar (34 %). Jackson (2.3 MB) is
  there only because Arrow's `Schema` builds an `ObjectMapper`, and it alone pulls `java.desktop`,
  `java.sql` and `java.xml` into a jlink image. Own code imports Arrow in 22 of about 950 files.
  Fat jar minus Arrow, Jackson and SLF4J: about 8.37 MB.
- For comparison, `com.ladybugdb:lbug:0.23.0` is 32.0 MB (99.9 % native libraries) and ships no
  macOS x86-64, musl, Windows arm64 or Android binary.
- Android: FFM is used in 140 main files (1,940 `MemorySegment` references); runtime fusion defines
  hidden classes from JVM bytecode; JFR and `java.lang.management` are used. None of these exists on
  ART as far as the audit knows (to be verified). Android is a port of the memory layer, not a
  packaging step. Spark 4.x supports JDK 17 and 21 while this project needs JDK 25, and Spark bundles
  its own Arrow.
- GraalVM native image was tried once (change 150.0: one 25-minute Community build, no PGO, an
  `Arena.ofShared` to `ofAuto` hack that violates the memory contract): open 17 vs 308 ms, warm
  7.4x slower on LDBC SF1 and about 41x on temporal, with an emulated Vector API. Its follow-up
  ("drop it or design an image-safe memory model") was never numbered.

## What Changes

- Accept any 64-bit little-endian OS (Linux aarch64, macOS): relax `PlatformSupport`, add a
  `FileChannel` positional-read fallback beside the FFM `pread` path, keep cooperative cancellation
  and interrupt safety, and test the fallback in CI.
- Make the Vector API optional: an interpreter-and-scalar build runs without the incubator flag.
- Optional modules: codegen, regex (`re2j` and Unicode tables), Python export, `tools`, JFR events.
- If feasible, an Arrow C Data producer written directly through FFM (no JNI), and Arrow Java and
  Jackson out of the core with an optional Arrow adapter module. This conflicts with the AGENTS.md
  rule "Arrow-owned memory is the initial execution mode"; the maintainer decides it first.
- A written Android and native-image assessment: what a non-FFM buffer layer and an image-safe
  memory model would need, and what they would cost. No implementation unless decided.
- The producer design covers result-stream backpressure: the "one cap per kept batch" region
  amplification and Arrow `get_next` backpressure are untested (135.20 D5, D7).
- A process-level memory budget shared by several databases (Spark executors, small containers);
  40 left it to "a later change", and its heap = limit/4 split is unmeasured.

## Non-goals

- An Android build, a native-image distribution, or JDK versions below 25.
- Shading Arrow for Spark (decided after the Arrow-free core question).

## Capabilities

### Modified Capabilities
- `project/build`: platform validation, optional Vector API, optional modules, core-jar budget.
- `main/arrow-export`: pure-FFM C Data producer.
- `main/client-session`: the JNI extraction requirement goes if the producer lands.
- `python/embedding`: the Java runtime check.
- `storage/page-cache`: `FileChannel` fallback for interrupt-safe reads.
- `codegen/fused-stages`, `main/observability`, `function/strings`, `tools/inspect`: optional modules.

## Impact

`common` (`PlatformSupport`, Arrow use), `storage` (`NativeFile`), `main` (`StartupValidator`,
`ArrowExport`, `ClientSession`), `codegen`, `re2j`, `tools`, `build-logic`,
`runtime-dependencies.json`, `python/src/ladybug4j/_bridge`, CI workflow.
