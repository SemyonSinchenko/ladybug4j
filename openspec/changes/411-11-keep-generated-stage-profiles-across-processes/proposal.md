# Proposal: Keep generated-stage profiles across processes

Status: draft, design approved by the maintainer (2026-12-30), including its provisional values
(adjustable after measurement). Codegen block, part 11 of 11 (the former draft 412), from the maintainer's request of 2026-12-28,
a follow-up to the hybrid default (part 10). Scope to be designed. Revised the same day: the first
version stored class bytes; this one stores a profile of the stage keys, and keeps class bytes as an
alternative that has to pass a bound first.

## Why

In a hybrid engine, a short query runs interpreted because compilation finishes too late
(InkFuse, section V-B; Ladybug4j's adaptive mode behaves the same way). In Ladybug4j the cost is
JVM-specific:

- generating and defining the class;
- the C1 and C2 tier-up of the new class, about 50-140 ms of JIT time (decision of 151.2);
- the time until the engine knows that a stage is worth compiling (200 ms of interpreted time);
- a stage cache that lives only as long as the database process.

So every new process pays again for the same canonical stage keys. Cold start is already a gap:
on SF0.1 the first execution took 1,869 ms against native's 114 ms, and 1,139 ms with the JDK AOT
cache (`openspec/history/measurements.md`). Draft 406 ships an AOT cache for the engine's own
classes. Generated stage classes are not part of it.

### Which of these costs a file can save

| Cost per stage | Size | Saved by class bytes on disk | Saved by a profile on disk |
|---|---|---|---|
| Emit and define the class | 0.2-0.8 ms per class (ClassFile spike, legacy 104) | the emission part | no |
| C1 and C2 tier-up | 50-140 ms | no | no, but it starts earlier |
| Waiting for the compile trigger | up to 200 ms of interpreted time | no | yes |

Class bytes save the smallest item. Baumstark, Jibril and Sattler ("Adaptive query compilation in
graph databases", Distributed and Parallel Databases 41, 2023) persist LLVM machine code, which does
include the optimizer's work. Even there, loading a short query's code (5 ms from DRAM, 10-15 ms from
persistent memory) cost about as much as compiling it (5-10 ms).

## What Changes

1. **A persisted stage profile.** When a database closes, and at a bounded interval while it is open,
   write one small record per stage key, from part 5's by-key memory and from the winners of the
   planned forms that used the key:
   - the SHA-256 digest of the canonical key (`StageCacheKey.digest()`);
   - the accumulated interpreted time;
   - how often each path won, as a prior and not as a decision.

   The canonical key holds no literal, parameter value, table name or property name, and only its
   digest is written, so the file holds no user data.
2. **Use of the profile.** When a plan is prepared and one of its stages has a digest whose recorded
   time already reached the budget, its first execution requests the compilation at once instead of
   after 200 ms. Prepare itself still compiles nothing. Everything after the request is parts 6 and 7: the
   stage is warmed, measured, and used only if it wins.
   - The file is a hint. A missing, stale, truncated or wrong record changes when a stage is
     compiled, never a result. A digest collision causes at most one useless compilation.
   - Only stages that a prepared plan asks for are compiled. Nothing is compiled at open, because a
     digest alone cannot rebuild a stage.
3. **Scope of a file.** The records hold for one engine build, JDK feature release, CPU architecture
   and preferred vector width. Another combination starts a new file, because the winner can differ.
4. **Bounds.** A fixed number of records with least-recently-used eviction, and recorded times that
   decay, so that a workload of the past stops causing compilations.
5. **Location: one work directory (maintainer decision of 2026-12-29).** A new database option
   `workDir` (`work_dir` in Python, `--work-dir` in the CLI) replaces the spill directory option on
   every surface, with no alias. The engine keeps a fixed structure under it: `spill/` for spill
   files (unchanged behaviour: owner directories per open database, removed on close and when stale)
   and `stage-profiles/` for this change's profiles. Without a work directory there is no spilling
   and no written profile. Never a database directory; read-only deployments run without one.
6. **A shipped starting profile (maintainer decision of 2026-12-29).** The build runs a committed
   training workload (the one draft 406 uses for the JDK AOT cache) and writes the stage-key
   digests it produced into a read-only seed profile inside the distribution. Only which keys
   occurred is recorded, not their times, so the seed is reproducible. The seed is read whether or
   not a work directory is set; a written profile adds to it.

## Alternative: class bytes on disk

Kept only if the bound below shows that emission matters.

- **Bound, without a prototype:** `CompiledStageFactory` already records `renderNanos` and
  `compileNanos`. Loading from disk can save at most `renderNanos`, less the read and the checksum.
  Sum it over the first execution of each SF0.1 and SF1 LDBC/LSQB query and compare it with the
  query's time. Close the alternative if the share is within noise.
- If it survives:
  - The key needs the engine's build identity. Today it covers the emitter, ABI and kernel versions
    and the fingerprint of the definition bodies, but a stage also calls runtime helpers
    (`codegen.runtime`), whose changes only a manual version increase covers.
  - A checksum detects corruption, not tampering: whoever can write the directory can also write a
    matching checksum, and the engine would define and run that class. The directory must be created
    for its owner only, and the engine must refuse one that others can write, or the entries must be
    authenticated with a key kept elsewhere.
  - The class-file audit and the constant-pool allowlist run on loaded bytes as they do on emitted
    ones.

## To measure

- The time from the first execution until the generated path wins, for a repeated workload in a new
  process: today, with parts 5-7, and with parts 5-7 plus the profile.
- Whether the JDK AOT cache of draft 406 can hold profiles for the shared definition methods and
  runtime kernels that stages call. They are ordinary engine classes, so they are the better
  candidates. Expect hidden stage classes not to be archived on JDK 25; confirm and record it.
- Whether requesting compilations at the first execution slows short queries through competition for
  cores, at 1 and 8 workers.

## Gate

Cold first execution and first-N-executions latency on SF0.1 and SF1 LDBC/LSQB against parts 5-10
without the persisted profile:

- first-N latency (N = 10) improves beyond noise on the queries whose stages win in the steady state;
- no query's first execution is slower beyond noise;
- the rows are identical;
- a missing, truncated, corrupted, foreign-version or random file gives the same results as no file,
  and never fails an open, a prepare or an execution;
- two processes that share the directory never corrupt it, and the last complete write wins.

## Order

After parts 5-10 (archived); part 5 defines the by-key memory this change persists. Before draft
411-16, which also changes when a compile is requested and is measured against this change. It
shares the committed training workload with draft 406: whichever lands first adds the workload, and
the two are measured together.

## Capabilities

### Modified Capabilities
- `codegen/fused-stages` ("Adaptive compile trigger by measured time", "Code generation disclosure";
  with the alternative also "Bounded reclaimable cache" and "Canonical cache key")
- `common/spill` (the spill directory becomes `<workDir>/spill`)
- `main/client-session`, `python/embedding`, `python/cli` (`workDir` / `work_dir` / `--work-dir`
  replaces the spill directory option)
- `project/build` (the seed profile from the training workload)

## Impact

`codegen`, `common` (spill root), `main` (the `workDir` option and its lifetime), `python` (option
and flag rename), `build-logic` (seed profile). Without the alternative, the engine loads no
executable content from disk, so no security review of class loading is needed.
