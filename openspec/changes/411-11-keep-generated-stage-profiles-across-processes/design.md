# Design: Keep generated-stage profiles across processes

Status: D1–D4, D6 and D7 built (2026-12-30); D5 (seed) not built, waiting on the maintainer's choice of
training workload. "As built" notes below record where the code differs from the reviewed text.

## D1. One work directory

`DatabaseOptions` gets `workDir` (key `work_dir`), replacing `spill_directory`; `OpenOptions` and
`ClientSession.open` take a work directory string instead of the spill directory string (empty: none);
Python `Database(work_dir=...)` replaces `spill_dir`, the CLI `--work-dir` replaces `--spill-dir`.
`max_spill` / `--max-spill` stay and still need a work directory. No aliases.

Structure (created on demand, owner-only permissions where the file system has them):

```
<workDir>/
  spill/ladybug4j-spill-<pid>-<random>/     SpillManager owner directories, as today
  stage-profiles/<scope>/profile            this change
  stage-profiles/<scope>/profile.<pid>-<random>.tmp   in-flight writes
```

- `SpillManager` takes `<workDir>/spill` as its root; its stale-owner cleanup still matches only
  `ladybug4j-spill-*`, so nothing outside `spill/` is ever removed by it.
- The spill quota counts files under `spill/` only. A profile is bounded by its record count (D3).
- A work directory that is a file, or cannot be created or written, fails the open with the existing
  invalid-options error before any database file opens, as the spill directory does today.
- People-facing text (help, docstrings, error messages) says "a directory for temporary files and
  saved query statistics", with no internal names.

## D2. Scope of a profile

`<scope>` = hex SHA-256 prefix (16 characters) of: engine build identity (engine version plus a
digest of the engine's own classes, fixed at build time), JDK feature release, `os.arch`, preferred vector bit size. Another scope
starts an empty profile; old scopes are left in place, and at most 8 scope directories are kept
(least recently modified removed at open).

As built: the scope is the emitter versions (`StageBytecodeEmitter`, `OperatorStageEmitter`), the
kernel-body fingerprint, the JDK feature release, `os.arch` and whether the Vector API module is
present. No engine-version or class digest: the build does not produce one today, and the stage keys
already carry every emitter version and the kernel-body fingerprint, so a key whose generated code
changes gets another digest and its old record is never matched. The preferred vector size is left
out because reading it needs `jdk.incubator.vector` outside the pinned Vector API kernel sources;
hosts of one architecture with different vector widths share a profile, and their records differ
only in measured time, which decays.

## D3. Record and file format

One binary file, little-endian, written whole:

| Field | Size |
|---|---|
| magic `LBJSTGP1` | 8 |
| format version (1) | 4 |
| record count `n` (at most 4,096) | 4 |
| `n` records: key digest (32), interpreted nanos, decayed (8), generated wins (4), interpreted wins (4), last-use epoch day (4) | 52 each |
| CRC-32C of everything above | 4 |

At most about 213 KB. A file with a wrong magic, version, count, size or checksum is ignored whole
(counted by the store's `rejected()` counter, read by tests; not yet a query-profile metric), never repaired, never a failure.

## D4. Reading and writing

- Read once at database open (seed plus written profile) into the per-database `StageDemand` as
  priors: a key whose recorded nanos reached the compile budget is marked "requested at first
  execution". Wins are priors for part 7's choice only before both paths have measured samples.
- Written at close and at most once a minute while open, from `StageDemand`: merge with the file
  on disk (re-read just before writing; the larger decayed nanos and the summed wins win per key),
  decay nanos by 0.5 per day since last use, keep the 4,096 most recently used, write to the `.tmp`
  file, `fsync`, atomic rename over `profile`. Two processes may race; the last complete rename wins
  and a reader never sees a partial file.
- As built: a record's interpreted nanos start at the decayed prior, so the warm rule and the compile
  budget see it from the first flush; the starting path of a region's or operator's path choice is
  the one with more wins. Because the prior already reaches the budget, the first execution also
  pays the cold-compile share (the interpreted batches until the compile lands) without the
  warm-up the earlier process paid; the gate measures that first execution.
- Writing runs on the closing thread or the compile service's thread, never on a worker, and its
  I/O failure is logged once and disables writing for the database.

## D5. Shipped seed (built 2026-12-30, maintainer's decisions)

- Training workload (maintainer, 2026-12-30): the LDBC benchmark queries
  (`benchmark/harness/workload/queries`) and the LDBC shapes (`.../ldbc-shapes`, their `{{name}}`
  parameters filled from the SF0.1 set of `parameters.json`), over the committed
  `fixtures/native-v49/optimizer/benchmark-small-db`. The maintainer asked for a committed small
  fixture database rather than a generation script; the existing benchmark-small database is that
  database (built from the same benchmark schema), so the seed adds no binary file. LSQB uses
  another schema (Message, City, Country) and would need a new binary database; its stage shapes
  (internal-ID inequalities, `count(*)`) also occur in the LDBC set, so it is left out.
- Prepare alone creates the stage keys, so the generator (`StageSeedGenerator`, main test sources)
  prepares each query and writes `StageDemand`'s digests; nothing is timed, the output is
  reproducible (checked twice: identical, 32 keys).
- Format: text, not the binary profile format (maintainer's preference against binary files):
  comment lines, then one lowercase hex digest per line, ascending. A resource of `codegen`
  (`stage-seed.txt`), loaded once; a malformed, unsorted or oversized file fails loading.
- `make stage-seed` (Gradle `:main:writeStageSeed`) rewrites it; `StageSeedTest` fails with that
  command in its message when the committed file is stale (every emitter or kernel-body change
  that alters a seeded key's text changes its digest).
- A seeded key without a profile record starts at the compile budget. Option
  `CodegenOptions.stageSeed`, benchmark option `codegen.stageSeed`, off by default until the gate:
  with it on, workload-shaped keys compile at their first execution, which changes when short
  statements compile; two existing tests whose shapes match seeded keys showed that.

## D6. Safety

- Digests only: no literal, parameter value, table or property name is written.
- A record changes only when a stage is compiled, never which path runs before it is warm and
  measured, and never a result. A digest collision costs one useless compilation.
- No executable content is loaded from disk (the class-bytes alternative stays closed unless its
  bound passes).

## D7. Tests

- Format: round trip; every truncation, bit flip, wrong version and oversize count is ignored and
  counted; a foreign scope is not read.
- Concurrency: two databases in two processes sharing a work directory write in a loop; every read
  file is valid. As built: two writer threads over two stores and one work directory, with a reader
  thread; the rename and the merge do not depend on the process, and a forked JVM in a unit test
  costs more than it adds.
- Behaviour: with a profile that marks a key, the first execution requests its compile before
  200 ms of interpreted time; results equal interpreted; without a work directory nothing is written.
- Option rename: Java, Python and CLI tests move from the spill directory to the work directory;
  spill files land under `spill/`; stale cleanup leaves `stage-profiles/` alone.

## D8. Gate (unchanged from the proposal)

Cold first execution and first-10 latency on SF0.1 and SF1 LDBC/LSQB against the tree without
profiles, 1 and 8 workers, at least four forks, with a seed only, with a written profile, and with
neither.

## Open for the maintainer

- The decay (0.5 per day) and the 4,096-record bound are unmeasured first values.
- Whether the training workload is LDBC/LSQB SF0.1 shapes over a small committed fixture, or a
  synthetic set that covers each fused-stage form once.

## Gate result (session B)

Scope: AWS c7i.4xlarge host C, 2026-12-31 00:45-05:20 UTC, cpuidle C1E/C6 off, one session. Head = the working tree with 411-18, 411-11, 411-16 and 478 stacked (options at their defaults unless named); base = committed `ee405bb9` (411-17 and 444). Cold cells: 4 forks x (cold execution + 20 runs; LDBC 10 runs), 1 worker on CPUs 2-3 unless named; ratio = geomean over queries of the per-query geomean over forks. Warm cells: matrix kit windows 10 s warm-up, 3 s measure. "Profile" = a prime run of 4 forks writes the work directory, then the measured run reads
it. Reduced from D8: temporal-medium, the compute suite and LDBC SF1 cold, 1 worker; no SF0.1,
no LSQB, no 8 workers.

| Cell | temporal first / sum20 | compute first / sum20 | LDBC first / sum10 |
|---|---|---|---|
| twin vs adaptive (noise) | 0.989 / 1.013 | 1.020 / 1.026 | |
| seed vs adaptive | 1.031 / 1.012 | 1.060 / 1.015 | |
| profile vs adaptive | 1.012 / 1.030 | 1.059 / 1.046 | |
| seed + share vs share | 1.016 / 0.975 | 1.014 / 1.032 | 1.057 / 1.237 |
| profile + share vs share | 1.044 / 0.982 | 1.025 / 1.024 | 1.071 / 1.193 |

Profiles and the seed work as built: temporal's first execution compiles regions 1-3 instead of
region 3 alone. They gain nothing on temporal and compute. On LDBC SF1 they lose: 1.06-1.07 on the
first execution and 1.19-1.24 on the 10-run total, worst on short queries (q04, q21, q25, q29 at
1.9-2.9x). Compiling at a short statement's first execution costs more than its interpreted run
saves. The profile store is on whenever a work directory is configured. What to keep (work
directory only, profiles opt-in, or neither) is the maintainer's decision.

## Decision after the gate (maintainer, 2026-12-31)

Stage profiles stay, opt-in: `WorkDirectory.keepStageProfiles` (Java, default off, needs a
directory; `WorkDirectory.stageProfileDirectory()` is `null` otherwise) and benchmark option
`work.stageProfiles`. A work directory alone only spills. The Python `work_dir`, the CLI
`--work-dir` and the client session do not switch profiles on, and their help no longer promises
saved query statistics. The seed stays opt-in as `codegen.stageSeed`. Reason: the gate above
(no gain on temporal and compute, a loss on cold LDBC short statements).
