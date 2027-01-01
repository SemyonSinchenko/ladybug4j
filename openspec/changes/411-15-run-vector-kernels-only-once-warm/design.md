# Design: Run Vector API kernels only once warm

## Context

The proposal's step 1 (JMH of the compare flavour cold and steady) ran on 2026-12-30 (numbers in the proposal).
Its step 2 depends on whether the cold cost shows end to end. This design records that audit (2027-01-01); the
decision on step 2 is open for the maintainer.

## Audit: the cold cost end to end

Method: one bench jar (the tree after 411-2), run as is (`vec`) and with the workers' `jvm-options` resource
lacking `--add-modules=jdk.incubator.vector` (`novec`), so `PlatformSupport.VECTOR_API` is false in the
workers and every Vector API flavour is off: the interpreter's `INT64`/`DOUBLE` arithmetic word kernels, the
vector internal-ID hash and the generated compare flavour. No code change. AWS c7i.4xlarge host C (512-bit
preferred species, so every flavour is on in `vec`), cpuidle C1E/C6 off, JDK 25.0.4, benchmark runner
directly, adaptive mode, 1 worker on CPUs 2,3; scenario-medium 4 cold forks and 20 series runs, LSQB SF1 and
LDBC SF1 3 forks and 10 runs. Medians over forks; checksums equal on all 88 queries (four scenario queries fail
on the host's older scenario database in both jars and are left out).

| workload | queries | first execution vec/novec (geomean) | first 5 runs | settled (last 3 runs) |
|---|---|---|---|---|
| scenario-medium | 49 | 1.022 | 1.003 | 0.969 |
| LSQB SF1 | 9 | 1.024 | 0.997 | 0.980 |
| LDBC SF1 | 30 | 1.020 | 0.990 | (10 runs do not settle) |

Queries whose first execution is slower with the flavours in every fork: `node-double` 896-968 ms against
803-861 (+11 %), `hub-sparse-1e-2-d16` 3,344-3,370 against 3,026-3,186 (+10 %), `node-int128-div` +8 %,
`hub-sparse-1e-1-d16` +29 % (median; forks overlap). In adaptive mode no generated stage runs at the first
execution, so the cost is the interpreter's flavours and the vector hash, plus the one-time initialization of
the Vector API classes (about 14 ms in the proposal's JMH).

## What the audit means for step 2

- The bound: about 2 % of a first execution at the geomean of three suites, about 10 % (80-300 ms) on the
  queries whose first batches run vector kernels; after five runs the flavours are even.
- The proposal's mechanism runs a kernel's scalar loop until the kernel is warm, warmed on real batches by
  411-6's warm-up. A vector kernel becomes warm only by running: warming it on dry batches in the foreground
  spends the same interpreted Vector API time on the query path that the mechanism is meant to avoid, and a
  call-count switch without running the kernel never compiles it. Only a warm-up off the query path (a
  background thread, as 411-14's shadow thread) removes the cost.

## Open decision (maintainer)

1. Close step 2 on its bound (2 % geomean; the 10 % cases are first executions of single-table numeric scans),
   keeping the flavours from the first batch; or
2. fold it into 411-14: the shadow thread also warms each vector kernel on synthetic words off the query path,
   and the interpreter takes the flavour once the kernel is warm; or
3. a process-level pre-warm of the Vector API kernels at database open on a spare core.

411-2's item 3 (the compare flavour's operator as an `int`) is not settled by this audit: the compare flavour
runs only in generated stages, which do not run at a first execution in adaptive mode; its JMH cost (one shared
kernel reached by six operators: 6,510 ns and 44 KB per call) applies where the kernel is not inlined into a
stage with a constant operator.
