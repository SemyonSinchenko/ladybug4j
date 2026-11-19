# Design

## Context

Change 135.6 gate data and change 135.6.1's D2 and D3 (`.agents-memory` hints only; the numbers that
bind are in those changes' design documents).

## Decisions

### D1. Reproduce and discriminate

One AWS host, one worker on one CPU, kit settings with `--measure-min 5s`.

- 16 forks each of q10 (interpreted) and q12 (adaptive), with `-XX:+PrintCompilation` and
  `-XX:+UnlockDiagnosticVMOptions -XX:+LogCompilation`.
- Each fork is labelled fast or slow by its steady median.
- Per label: which hot ladybug4j methods have C2 versions, their sizes, inlining of the per-row
  callees, OSR versions, and uncommon traps.
- Then 8 forks per query under `perf stat` for instructions per execution and IPC.

### D2. Remedy

- A profile-dependent compilation of an operator method: restructure it under change 135.6's rule
  (small loop methods, rare paths apart), add it to `HotLoopJitTest`'s watched methods, and gate
  with 16 forks: no slow state left for q10, and q12 at its fast state in every fork, or the
  maintainer accepts the remainder.
- Anything else: record the cause and the excluded causes in this design.

## Results (2026-11-19)

Setup: AWS c7i.4xlarge, HEAD 5ca36531 plus changes 135.5.1-135.6.1. One worker on CPU 2, kit
settings with `--measure-min 5s`.
- Host A: q10.
- Host B: q12 (adaptive). For each query, 16 plain forks and 16 forks with `LogCompilation`.
- Host C: 8 single-fork runs of each query under `perf stat`.

How often each state occurs, by steady median (second half of warm-up plus measured runs):

| query | plain forks | logged forks |
|---|---|---|
| q10 | 0 of 16 slow (84-120 us) | 1 of 16 slow (247 us; others 82-104 us) |
| q12 | 5 of 16 fast (1037-1085 us; others 1354-1437 us) | 2 of 16 fast (1015, 1075 us; others 1362-1472 us) |

q10. The slow state seen in change 135.6's gate (9 of 16 forks at about 0.33 ms) is rare now, with
no engine change in between; the only code difference is the runner's time-based measured window.
- It cannot be attributed from one slow fork.
- Under `perf stat`, every q10 run settles at 487-495 us, 5.7 times its plain time, while q12 is
  1.5 times slower. Counting with inherited counters makes each context switch expensive on this
  virtualized PMU, and q10 is dominated by its per-execution hand-offs (about 15 context switches
  per execution).
- So q10's time depends strongly on the cost of thread hand-offs. A slow state of 0.33 ms is
  consistent with hand-offs that cost more for a whole fork. This is not proven.

q12. The two states execute different code:
- Under `perf stat`, the two faster runs execute about 15-16 M instructions per execution (whole
  fork divided by executions) at IPC 2.3, against 22-26 M at IPC 2.5-2.8 for the six slower ones.
- The forks agree on everything the runner records about the query: generated regions, fallback
  reasons, cache events, owners and morsels per execution, and context switches per execution
  (14.4-14.6 fast against 14.7-14.9 slow).
- The C2 code differs:
  - Only the slow forks compile, as separate methods, `GeneratedRegionState.evaluate`, `saveR...`
    and `resto...`, `StageFrame.reset...`, `AdaptiveRegion.status`, `PackedChildSlices.en...`,
    the bit-unpacking codec methods, `ExecutionRegion.allo...`, `WorkerContext.<init>` and
    per-execution close paths (`ResultSet.close`, `MemoryGovernor.close`, `closeQuery`).
  - Only the fast forks compile `DataChunkState.close` and `closePackedSlices` as 5.7-6.0 KB
    versions (0.7-1.1 KB in slow forks), the result hand-off path
    (`LinkedBlockingQueue.take`, `ResultHandOff.markProductionDone`, `ResultStream.next`), and
    `ChunkedNodeGroup.scan` at 8.1 KB.
  - So the fast forks' C2 versions inline the generated region's state handling and the decode
    helpers into larger callers, and the slow forks call them. No single method separates the
    states as one OSR compilation did in change 135.6.

Not attributed, decision (agent, under the maintainer's away authorization): no restructuring.
- No single profile-dependent method explains q12's states, and q10's state does not reproduce.
- A remedy would be guesswork against the change 135.6 rule ("restructure the method with the OSR
  evidence").
- The question stays open for the next checkpoint, with these facts.
- The pipeline-runtime delta drafted for possible further methods is therefore dropped.

Runner defect found and fixed. The runner's C2 count of generated stage classes was always zero
on JDK 25:
- generated stages are hidden classes, whose names in compilation events end in `/0x...`;
- the pattern matched only the bare `Stage_<hash>` name;
- the logs show `Stage_aaa79de1a9aae111/0x... run` compiled by C2 (1672 B) in every q12 fork.

`BenchmarkWorker.STAGE_CLASS` now accepts the suffix, with a unit test, and the perf-harness
requirement gains a scenario for it. Every `c2` fact of generated stages in earlier results is
therefore invalid.

Further finding, not changed here: in adaptive mode, the codegen `compileNanos` of the warm-up and
measured phases sum to thousands of seconds per fork (q12: 2.8-4.8 x 10^12 ns). The runner adds
`QueryProfile.codegenCompileNanos` of every execution, and each execution's profile appears to
repeat the region's one compilation time. The requirement says "the total compile time", so the
sum over executions double counts. To be fixed when the runner's codegen facts are next touched;
noted for the maintainer.
