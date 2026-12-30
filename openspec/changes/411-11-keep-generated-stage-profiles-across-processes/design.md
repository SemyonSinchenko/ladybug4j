# Design: Keep generated-stage profiles across processes

Status: for the maintainer's review (2026-12-29). Nothing here is built.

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
(counted in the profile as `stageProfileRejected`), never repaired, never a failure.

## D4. Reading and writing

- Read once at database open (seed plus written profile) into the per-database `StageDemand` as
  priors: a key whose recorded nanos reached the compile budget is marked "requested at first
  execution". Wins are priors for part 7's choice only before both paths have measured samples.
- Written at close and at most once a minute while open, from `StageDemand`: merge with the file
  on disk (re-read just before writing; the larger decayed nanos and the summed wins win per key),
  decay nanos by 0.5 per day since last use, keep the 4,096 most recently used, write to the `.tmp`
  file, `fsync`, atomic rename over `profile`. Two processes may race; the last complete rename wins
  and a reader never sees a partial file.
- Writing runs on the closing thread or the compile service's thread, never on a worker, and its
  I/O failure is logged once and disables writing for the database.

## D5. Shipped seed profile

- The training workload is committed (queries plus a small committed fixture database; shared with
  draft 406). A build task runs it in `ADAPTIVE` mode in a fresh JVM and writes the set of stage-key
  digests it produced, sorted, into the seed (same format, nanos set to the compile budget, wins 0),
  packaged as a resource of the `codegen` module.
- Reproducible: the digest set depends only on the workload and the build, not on timings; a test
  checks that the committed workload yields the packaged seed.
- The seed is read even without a work directory. The seed's scope is the build identity only (it
  holds no measurements), so it applies on every JDK and CPU.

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
  file is valid.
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
