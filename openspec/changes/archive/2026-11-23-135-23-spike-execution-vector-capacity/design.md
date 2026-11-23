# Design

A spike with one kept outcome: the execution vector capacity is an execution parameter (default
2,048, the contract constant, unchanged). A different default or a per-pipeline choice is decided in
change 135.25.

## D1. The parameter

`ExecutionOptions.vectorCapacity`, a power of two in [1,024, 65,536] (a power of two because the
frontier stop checks mask with `capacity - 1` and heap scratch grows by doubling). Its default is
`Limits.DEFAULT_VECTOR_CAPACITY`; the `capacityTest` task alone overrides the default through the
system property `ladybug4j.vectorCapacity`. The capacity reaches the graph, processor and storage
code through constructors or the capacity of the chunk an operator is given. It is not a user
setting: no CLI flag, `--help` text or Python option; the benchmark runner sets it with
`--engine-option execution.vectorCapacity=N` and records it in the result document's engine
options. `VectorCapacityArchitectureTest` (a source scan, since javac inlines the constant) allows
the contract constant only in the options default, in `Limits` itself and in the native release
geometry text. The contract files are unchanged.

## D2. Decode windows stay format facts

Scan batches follow the output chunk's capacity. Format windows stay fixed and independent of it:
range alignment to the chunked-node-group capacity (2,048), the 2,048-slot committed version
vectors, the CSR header and count decode windows, the list child decode batch, and the index
rebuild scan batch (which runs outside any execution). `VectorCapacityScanTest` scans a fixture
node table and a relationship expansion at 1,024, 2,048, 4,096 and 16,384, including a node range
aligned to the node-group capacity but not to the larger capacities.

Two main-spec requirements stated the vector capacity as a literal: native-node-scan "Projected
morsel scans" ("at most 2,048 rows") and native-csr-scan "Packed one-hop expansion" ("at most 2,048
children"). In native, that number is `DEFAULT_VECTOR_CAPACITY`, not a format window, so both now
say "at most the execution vector capacity (2,048 by default)"; at the default nothing changes.
Flagged for the maintainer in change 135.25.

## D3. Tests at the measured capacities

`capacityTest` (`-PvectorCapacity=N`, `make capacity-test`) runs the graph, processor, codegen and
main suites with the default capacity at 1,024 and then 16,384; both pass. It is not part of
`check`, because it roughly doubles the build. Test sources with hand-written 2,048-row batches run
at no less than 2,048; tests that count default-size batches pin the default explicitly.

## D4. A defect of change 135.16 fixed here

`InterpreterKernelSourceTest` fails for any committed source file whose name ends in `Kernel.java`
(build-time kernels are generated, never committed). Change 135.16 added
`processor/ScanPredicateKernel.java`, and its gate passed only because `:expression:test` was up to
date: the test scans every module's sources, but its task declared none of them as inputs. The
interface is now `ScanPredicateStage`, and the expression test task declares every module's Java
sources as inputs, so a change anywhere reruns the scan.

## D5. Measurement

AWS c7i.4xlarge, 2026-11-22, interpreted, one worker pinned (and four workers at 2,048 and 16,384
for LDBC), two forks per run, C1E/C6 disabled, native in the same session, one run per capacity in
the order 2,048, 16,384, 1,024, 4,096, 8,192. Checksums equal at every capacity. Geometric means of
time per query against 2,048 (heap allocated per execution in brackets):

| Cells | 1,024 | 4,096 | 8,192 | 16,384 |
|---|---|---|---|---|
| LDBC SF1, 15 heavier queries, 1 worker | 0.857 (0.95) | 1.250 (1.10) | 1.378 (1.29) | 1.714 (1.57) |
| LDBC SF1, 4 workers | | | | 1.791 (1.64) |
| LDBC SF0.1, 30 queries, 1 worker | 0.935 (0.94) | 1.141 (1.08) | 1.394 (1.24) | 1.796 (1.50) |
| LDBC SF0.1, 4 workers | | | | 1.806 (1.49) |
| typed medium core, 20 cells | 1.057 (1.19) | 0.972 (0.90) | 0.968 (0.95) | 0.957 (1.16) |
| temporal medium, 20 queries | 1.051 (0.86) | 1.011 (1.25) | 1.024 (1.76) | 1.038 (2.71) |
| fan-out, 24 queries | 0.978 (0.94) | | | 0.947 (1.82) |

Peak RSS moved by at most 5 %. Ratios at 2,048 against native: LDBC SF1 1.78 and SF0.1 1.73 at
one worker (1.03 and 0.74 at four), typed 1.03, temporal 0.52, fan-out 1.89.

The LDBC queries, which serve bound nodes, expand and look up, get slower with every doubling
above 2,048 (the worst cells reach 3-4.8x at 16,384: q17, q19, q10) and faster at 1,024 (q11 0.51,
q21 0.49). Pipelines of fixed-width scans, filters and aggregates gain a little from wider batches
(typed 0.96-0.97 from 4,096 on; fan-out `d1024` sums and filters 0.83-0.84 at 16,384) and lose a
little at 1,024. Temporal stays within 5 %.

## D6. Recommendation (for change 135.25)

Keep 2,048 as the default: no single capacity wins everywhere, and 2,048 is within 7 % of the best
for every cell set except LDBC SF1 (1,024: 0.857). A per-pipeline choice from exact plan facts fits
the data: a smaller capacity (1,024) for pipelines that serve bound nodes from an extend or a lookup,
and a wider one (4,096-8,192) only for pipelines of fixed-width scans, filters and aggregates
without an extend, decided once per pipeline at mapping time. Worth a follow-up change with its own
gate; the parameter this spike keeps is its prerequisite.

The local `check` passes except `checkDatasetManifest` (the LSQB pins, as at HEAD).
