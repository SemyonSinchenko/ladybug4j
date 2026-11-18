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
replacement on, under change 135.5.1's measurement (compile-quiescent warm-up, a spare CPU for
1-worker cells):

- 8 forks each of q11, q12, q17 and q19;
- LDBC SF0.1 and SF1 1-worker cells.

Accepted when:
- the OSR compilations of the restructured methods stay within the guard's bound in every fork;
- each target's slowest-to-fastest fork spread is at most 1.3, or the maintainer accepts the
  measured remainder;
- nothing regresses beyond the noise rule.
