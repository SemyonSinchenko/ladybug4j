# Proposal: Stabilize two allocation tests in graph and storage

Status: draft stub, from change 530 (2027-01-02); not implemented.

## Why

The `slowCheck` gate of change 530 (maintainer's laptop dev container, 12 cores, host load
average about 5-20) failed once in `:graph:allocationTest`:

`BidirectionalShortestSearchTest.runsAllocateNoHeapPerEdge` (`BidirectionalShortestSearchTest.java:334`):
"bidirectional run allocation depends on row count: 0 bytes per iteration for few rows, 795 for
many rows (tolerance 256)".

It failed again, with the same 795 bytes, in the next `slowCheck` of change 530, and passed 3 of 3
when rerun alone.

In that second `slowCheck`, `NodeDegreeMomentsTest.aPassAllocatesNothingPerNode`
(`:storage:allocationTest`, `NodeDegreeMomentsTest.java:154`) also failed: "degree-moment pass
allocates per node: 42637 bytes per pass over 3,000 nodes, 43384 over 100,000 (tolerance 128)". Rerun
alone on an idle host it failed 1 of 3 (43,024 against 43,360). A pass allocates about 43 KB that
does not scale with nodes, and that constant varies by a few hundred bytes between runs, more than
the tolerance: either the constant part is not fixed (find what varies) or the test must measure
the per-node part without it.

Neither test reaches the code changes 479-530 touched. The shape matches change 479: a steady heap allocation of
a few objects per run in one JVM and none in another, which points at an escape-analysis outcome
of the 4,000-node ladder's compilation rather than at a per-edge allocation. The test warms up with
one run before measuring.

## What Changes

Find the allocating site (run the test under `-XX:-DoEscapeAnalysis` and with a JFR allocation
profile of the large-graph rounds; for the degree-moment pass, of its 43 KB per pass). If `BidirectionalShortestSearch.run` or `fill` allocates an
object per run that C2 only sometimes removes, remove the allocation in the engine. If the 795
bytes come from warm-up (interpreted or C1 code during the measured rounds), warm both sizes to C2
before measuring. Never raise the tolerance.

## Gate

The test passes repeatedly in `:graph:allocationTest` with CPU-bound processes beside it, and
without escape analysis.
