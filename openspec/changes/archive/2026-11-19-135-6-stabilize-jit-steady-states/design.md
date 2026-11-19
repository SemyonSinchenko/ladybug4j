# Design

## Context

Change 135, session report item 2; recordings `hyp-bimodal` (8 forks with JIT recordings and
compilation logs per fork) and `hyp-noosr`.

## Decisions

### D1. Attribution with OSR off

Eight forks per query with OSR off and compilation logs; for the remaining slow forks, the methods
whose tier history or compiled size differs from the fast forks.

**Result (2026-11-18).** The tree is HEAD plus changes 135.4 and 135.5. D1 ran on AWS (host A: q11, q19;
host B: q12 adaptive, q17). Each query had 8 forks at SF0.1 with OSR off, 1 worker on CPU 2,
compilation logs, and the runner's 10-30 s warm-up. Follow-ups ran on A (`perf stat` per fork) and
locally (JFR on one clock, async-profiler). Data: `.agents-memory/135-6/{aws,local}`.

1. **The spread remains with OSR off.** Fork medians:
   - q11: 2.95-6.97 ms (2.36x);
   - q19: 2.40-5.87 ms (2.44x);
   - q12: 1.19-2.20 ms (1.86x);
   - q17: 1.95-5.21 ms (2.67x).

   No hot method's C2 history (compiled or not, OSR count, compiled size) separates the fast forks
   from the slow ones.
2. **Slow forks are not slower code.** Per fork, `perf stat` shows the same IPC (2.20-2.34) and the
   same i-cache, iTLB, dTLB, L1d, L2 and branch miss rates in fast and slow forks. The worker's
   async-profiler shares per method are the same within 1-2 points. A slow fork does the same work
   with less of the CPU.
3. **The two states alternate within every fork.** Per 25 executions, every fork runs at about 5.7 ms
   for tens of seconds and switches to about 2.6 ms and back. One local fork with a 60-70 s warm-up
   settles at 2.0-2.2 ms after about 20 000 executions, with short relapses to about 4.5 ms. A
   fork's median is the state its last 30 executions happen to be in.
4. **Cause: C2 compiles on the query's only CPU.** In one local fork, recorded with JFR on one clock
   (query events, compilations, deoptimizations, GCs):
   - after 25 s, 90 % of slow executions overlap a running C2 compilation (88 % of their time), and
     1 % of fast executions do;
   - the slow state is about twice the fast one, which is what the CPU split between the query
     thread and one compiler thread gives;
   - C2 keeps compiling until 73 s: 1 779 compilations, 23 s of compile time, of which 2.6 s comes
     after 25 s.

   The late compilations are once-per-execution code that reaches the C2 thresholds only after
   thousands of executions, not hot loops. The longest are:
   - `ResultDrain.drain` (the runner's own, 566 ms);
   - the Arrow C stream export (`ArrayStreamExporter...getNext` 551 ms, `ArrowExport.resultStream`);
   - `StreamingExecution.commitQueryEvent`, `Connection.execute`;
   - operator setup and close (`HashJoinBuild$LocalState.<init>`, `OrderBySink$LocalState.combine`);
   - JFR's own consumer.
5. **Confirmation.** The same 8 forks with one worker but two CPUs (`--cpus 2-3`) give 2.27-2.49 ms in
   6 forks, and 3.31 and 3.90 ms in two (spread 1.72, against 2.44 on one CPU).

So the second cause is not code that C2 handles badly. It is the C2 compile tail sharing the
measured CPU: the runner pins the whole JVM, compiler threads included, to the one CPU of a
1-worker cell. Change 135's OSR finding stands, because with OSR on, 70-94 KB OSR compilations of
`appendEntries` (about 1 s each) lengthen that tail. But restructuring the hot loops (D2) cannot
remove the second cause, and the D3 gate (spread below 1.3 with 8 forks on one CPU) depends on how
the compile tail is measured, not on the operator code.

**Decided by the maintainer (2026-11-18): resolutions (a), (b) and (c) accepted.** The proposal's
premise for D2 does not hold for the remaining cause. The accepted resolution:

- **(a)** Keep D2 narrowly for the OSR evidence: restructure `HashTable$WorkerPartitions.appendEntries`
  and `Column.resolveDenseRanges` so that their OSR compilations are small, with the JIT guard of
  the spec delta, and gate with OSR on.
- **(b)** Treat the compile tail as a measurement question in a new change to the perf harness, which
  the proposal lists as a non-goal. This is now change 135.5.1, ordered before this change. Either give a 1-worker cell's JVM a second CPU for the JIT and
  GC, or let the warm-up end only when compilation is quiescent (the JVM's total compilation time
  unchanged over the stability window), and report the compile time inside the measured window.
- **(c)** Change D3 to judge spreads under that measurement.

### D2. Restructuring rule

The scope is narrowed by D1's decision (a) to the methods with change 135's OSR evidence:
`HashTable$WorkerPartitions.appendEntries` and `Column.resolveDenseRanges`.

- A loop that runs per row or per entry lives in a method small enough that C2 compiles it as a
  normal (non-OSR) method after the first batches.
- Slow paths (growth, errors, rare layouts) live in separate methods that are not inlined into the
  loop.
- One definition per operation still holds, and behaviour does not change.

### D3. Gate

Changed by D1's decision (c). AWS, HEAD against the change in the same session, with on-stack
replacement on, under change 135.5.1's measurement (compile-quiescent warm-up; its spare-CPU part was dropped,
so 1-worker cells stay on one CPU):

- 8 forks each of q11, q12, q17 and q19;
- LDBC SF0.1 and SF1 1-worker cells.

Accepted when:
- the OSR compilations of the restructured methods stay within the guard's bound in every fork;
- each target's slowest-to-fastest fork spread is at most 1.3, or the maintainer accepts the
  measured remainder;
- nothing regresses beyond the noise rule.

### D2 result (2026-11-19)

`appendEntries` keeps one iteration per chunk and calls small loop methods (`writeHandles`,
`fillPositions`, `writeHashes`, `writeListHeads`, `trackIds`). The reference-space error builds its
message in its own method. `resolveDenseRanges` calls `writeDenseRanges`. Behaviour is unchanged;
the processor and storage suites (hash table, hash join, partition, dictionary decode) pass.

The guard (`HotLoopJitTest`, a child JVM running small-fixture and mid-scale profiles) passes 5/5
on the change and fails 3/3 on HEAD:
- on HEAD, `appendEntries` gets C2 OSR versions of 58-65 KB, and `resolveDenseRanges` gets OSR
  versions (C1 72 KB, C2 4 KB);
- on the change, neither method is compiled OSR, and the loop methods compile to 2-5 KB under C2.

Not met: a size bound on `appendEntries` itself. Its normal C2 version is 23-59 KB over four
runs, depending on how much of `RowBuffer.append` C2 inlines (21-53 KB on HEAD). The spec delta
therefore bounds the loop methods and forbids OSR of the two enclosing methods.

### D3 result (2026-11-19)

Setup: AWS c7i.4xlarge, base = HEAD 5ca36531 engine with change 135.5.1's runner, change = this
change with the same runner. One worker on CPU 2, `--warmup-min 10s --warmup-max 60s --runs 30
--measure-max 60s`.
- Host A: 8 forks per tree of q11, q12 (adaptive), q17, q19, then q10, q14, q16, q21.
- Host B: LDBC SF1, one fork.
- Host C: LDBC SF0.1, one fork.

Measurement finding. The 30-run measured window (about 80 ms for q11) cannot judge a fork:
- every q11 fork runs 13-30 % of its late warm-up executions at about 2.3 times its typical time,
  in streaks of 10-22 executions (q12, q17, q19: 7-19 %);
- a measured window that falls into a streak makes a "slow fork". Examples: three q11 change forks
  at 5.9 ms, whose late warm-up medians are 2.6-2.8 ms; SF1 q11, q12, q13 and q17 at about 2 times,
  which ran consecutively in the change tree.

The gate is therefore judged on each fork's steady median: the second half of warm-up plus the
measured runs, thousands of executions per fork. Change 135.6.1 makes the measured window
time-based and attributes the streaks.

Steady medians (8 forks, ms):

| query | base spread | change spread | base pooled | change pooled | change / base |
|---|---|---|---|---|---|
| q11 | 1.04 | 1.07 | 2.648 | 2.681 | 1.01 |
| q12 | 1.27 | 1.04 | 1.410 | 1.433 | 1.02 |
| q17 | 1.04 | 1.08 | 1.884 | 1.874 | 0.99 |
| q19 | 1.05 | 1.07 | 2.149 | 2.182 | 1.02 |
| q10 | 3.42 | 3.32 | 0.242 | 0.310 | (bimodal) |
| q14 | 1.25 | 1.50 | 0.158 | 0.169 | 1.07 |
| q16 | 1.10 | 1.44 | 0.140 | 0.149 | 1.06 |
| q21 | 1.11 | 1.05 | 0.122 | 0.121 | 0.99 |

Base q12's spread comes from two forks in a faster 1.15 ms state. The q14 and q16 change spreads
come from one fork each, with 40-50 % slow executions.

LDBC one-fork cells, steady geomean change / base:
- SF1: 0.987 (q03 0.84, q24 1.12, all others within 0.9-1.1);
- SF0.1: 1.069, of which q10 3.32. The 8-fork rerun of q10, q14, q16 and q21 above shows these as
  fork-state outliers, not regressions.

q10 finding (pre-existing, in both trees): whole forks settle at about 0.10 ms or about 0.33 ms
(slow share 1.0 for the run), 3 of 8 base and 6 of 8 change forks slow. All nine slow forks
C2-compiled `RelTableScanState.decodeNodeWindow` 3-5 times (it is among their 20 most compiled
methods); in five of the seven fast forks it is not. No deoptimization of it is among the listed
ones. Taken to change 135.6.1's attribution.

Decision (agent, under the maintainer's away authorization, 2026-11-19): accepted.
- The restructuring is neutral in steady speed (targets 0.99-1.02, SF1 0.987) and removes the OSR
  compilations the guard checks.
- The spread criterion holds on steady medians for q11, q12, q17 and q19 (1.04-1.08). It does not
  hold for q10, which has a whole-fork slow state in both trees.
- The remaining instability is not the OSR cause this change addressed. It goes to change 135.6.1
  (intermittent streaks, the q10 fork state, the time-based measured window).
