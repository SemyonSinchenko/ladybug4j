# Design

## Context

Change 131 design D5 (the step inventory) and D6 (the cut made and the open question).

## Decisions

### D1. Maintainer decision (2026-11-16): opt-in exclusive reads

The maintainer took the recommendation to change 131 D6's question. It can be revisited later.

- **One validation per query (maintainer follow-up, 2026-11-16).** Every query validates the
  checkpoint fingerprint once, at snapshot acquisition. The checks before each published batch
  and before end of stream are removed, with or without the option: they cost about 13 % of q03's
  CPU plus the end check (change 131 attribution), and they could not prevent a mixed read, only
  report one after the fact. A caller that needs a stable file while a query runs opens the
  database with `exclusiveReads`. The trade-off: without the option, a native checkpoint during a
  query can mix states in that query's results, and the next query is refused.
- **Default takes no lock.** Without the option, a native read-write process can open and
  checkpoint the database while Ladybug4j has it open, as the pinned native read-only mode allows
  (upstream `05d6f0f2a` removed the reader lock).
- **Opt-in `exclusiveReads` database option.** A database opened with it holds one shared
  whole-file `F_RDLCK` on the data file while any query of it runs. The lock is taken by the first
  running query and released when the last one ends, because POSIX record locks belong to the
  process and Java rejects overlapping locks within one JVM. While the lock is held no native
  writer can hold its exclusive `F_WRLCK`, so no checkpoint can rewrite the file during the query.
  The query validates the fingerprint once, after the lock is taken, to catch a checkpoint
  between queries.
- **Fallback.** When the lock cannot be taken, because a native writer holds its lock or the
  filesystem has no POSIX record locks, the query runs without the lock, as in the default mode,
  and the fallback is counted.
- **Cost to writers, accepted for the option only.** Native writers acquire their lock with
  non-blocking `F_SETLK` (`local_file_system.cpp:170`). A native writer that opens while a
  Ladybug4j query holds the shared lock fails at once with "Could not set lock on file". That is
  why the option is off by default.

- **Measurement (AWS c7i, LDBC SF0.1, one worker on one CPU, two forks, two rounds per
  mode).** Both modes validate once per query. Rows are equal in every run. The first lock
  implementation allocated `struct flock` in a fresh confined arena per `fcntl` call, which put a
  new memory session kind into the query thread's steady state; memory accesses in column
  decoding then deoptimized, and the option was 1.43x slower (geomean, q06 8.2x). With the
  struct allocated once per file the option costs 1.031x (geomean; drift between rounds 0.994
  off, 0.969 on), with q15 1.46x and q17 1.28x the largest outliers.

### D3. Maintainer decisions (2026-11-16): native-style result-set pool tried and removed; targeted cuts kept

The draft asked to keep "chunks, operator local states and their selection buffers" across
executions while "no lease outlives an execution", which contradict each other: chunks and
selections own native buffers. A fresh profile (AWS, SF0.1, one worker) put q03's worker build at
33.9 % of execution CPU, about a third native allocation and zeroing and two thirds heap shells,
and snapshot acquisition at 14 %. Native `v0.22.1` (`processor_task.cpp:52-80`, `processor.cpp:27`)
keeps one result set per thread for the last descriptor in a database-owned `ResultSetPool` and
still copies the operator tree and rebuilds every local state per execution.

- **Pool, tried and removed.** The maintainer first chose to mirror native: a database-owned pool of
  a pipeline's worker chunks and the flat vectors operators install, keyed by the prepared plan's
  pipeline, restored to their allocated state on reuse, as evictable `DERIVED` memory, used from a
  statement's second execution on. Two same-build A/Bs on AWS (LDBC SF0.1, one worker, engine option
  on against off; rows equal) measured it: 0.991 on minimums with two rounds, then 1.037 on minimums
  and 1.052 on the middle median with three rounds, q03 1.20 slower. A fresh region slice is one
  pointer bump and one zero fill, and restoring a pooled vector costs the same fill plus the pool's
  take, give-back, authority checks and slot clearing; native saves a `calloc` per execution that
  this runtime does not pay. The mechanism lost its measurement, so the maintainer had it removed
  (2026-11-16) rather than kept off. Operator local states were never reused: native rebuilds them,
  and reuse would touch 32 operators and about 120 places holding execution-scoped references.
- **Targeted cuts, kept.** Vector and scratch buffers that are region members are not zeroed a second
  time; the hash-aggregate scan grows its entry arrays per batch instead of allocating 2,048 up front
  (q08's worker build was 28 % `AggregateEntries`); pending-artifact sibling paths are derived once
  per file. The rest of snapshot acquisition (stat, header `pread` and compare) is required by the
  fingerprint requirements and stays.
- **Fixed-cost budget.** The drafted time bound for one-row queries is dropped with the pool: a
  wall-time bound in `check` is load-sensitive, and the gate measures fixed cost instead.

### D2. Gate

Accept when all three hold:
- SF0.1 at one worker is at least 15 % faster;
- the fixed spans of q01, q03, q08 and q09 are at least halved;
- no query is slower beyond the noise rule.

### D4. Gate result (AWS c7i, LDBC SF0.1, shallow idle; base the 130.1 tree, which change 131 measured neutral against)

- One worker, two forks, two rounds: head/base 0.909 on medians (drift 1.004 base, 0.960 head),
  0.948 on minimums; q03 0.87, q08 0.80, q09 0.89, q01 0.91 (minimums). Rows equal everywhere.
- Four workers: 0.828 on medians, 0.831 on minimums; q03 0.70, q12 0.54; no query slower beyond
  15 %.
- The gate tree still had the pooled result sets on (D3); their own A/B was 1.037-0.991 on
  minimums, so the archived tree, without them, is at least as fast.
- Medians on this instance are bimodal (q22 at about 5 ms in both modes of one run while its minimum
  stays at 0.6-0.7 ms), so minimums are reported beside them.
- q19 at one worker read 3.3x slower on minimums in the gate; a rerun of q19 alone (three rounds per
  tree) gave minimums 6.6-10.6 ms on the base and 6.7-16.4 ms on the head, the same spread, so it is
  noise of this instance, and four workers read 0.84.
- D2 is missed: one worker is 9 % faster, not 15 %, and the fixed spans are not halved. The
  remaining fixed cost is mostly heap shells of operator local states, which native rebuilds too.

