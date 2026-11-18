# Proposal

Depends on: 135-run-fourth-performance-checkpoint (findings, recordings and the offline analysis of
extension); 129-cut-per-bound-node-extend-cost (the extend model); 129-2 (page-pin window across
bound batches); 124-11, 124-12 (packed child slices).

## Why

The fourth checkpoint (change 135) measured one-hop extension as the largest structural gap to
native on warm small and medium data at one worker: typed `large` `extend` 6.2x native
(interpreted), 6.6x (eager), the fan-out ladder 4.1x, its filtered extensions about 6x, at IPC 3.8:
too many instructions, not stalls. The offline analysis (design D1) found that extension loses per
bound node, not per edge: native takes up to 2,048 bound nodes per call, decodes the relationship
rows of many of them in one pass and serves each node as a range of the decoded block, while
Ladybug4j flattens the bound side to one node per call and decodes, re-validates and publishes
that node's few rows each time (native 58-74 ns per bound node, Ladybug4j 229-420 ns). The
maintainer named this the most important finding and placed it, with the extend-step kernels
(change 135.2, formerly 148), first in the order (2026-11-17).

## What Changes

- **Decoded row window (E1):** the relationship scan decodes neighbour IDs and the projected
  relationship properties for a window of bound nodes in one pass, under the existing page-pin
  window rule, and serves each bound node as a slice and selection of that window: no copy, no
  compaction.
- **Whole bound batches (E2):** the extend takes the whole bound batch and flattens it in place as
  native's `ScanRelTable` does; per-node initialisation, chunk reset, view validation and
  packed-slice publication happen once per window or per bound batch, not per bound node.
- **Per-edge fast path (E5):** at high degree, a single pass per run of edges when no visibility
  tracking or mask applies.
- **UTF-8 reset (E4):** not a separate step. On `es-extend` the full offsets reset runs once per
  bound node because each bound node is its own output batch; the window serving of the other
  steps spreads it over the window (design D6). Changes 132 (X1) and 132.1 addressed a different
  cause, q17's flat-value window.
- **Instruction-count evidence:** instructions per bound node and per edge for Ladybug4j and native
  on the fan-out ladder and typed `extend`, before and after (spec delta).
- **Interface for change 135.2:** the decoded window is the neighbour batch the extend-step kernels
  of change 135.2 run on.

## Non-goals

- Pushed predicates and neighbour aggregates inside the extend (change 135.2, which evaluates them
  per window, interpreted and generated).
- Multi-parent output batches (change 129 D4's follow-up); hash grouping (change 135.3).

## Capabilities

### Modified Capabilities

- `storage/native-csr-scan`: bound capture skipping nulls and other tables; the per-edge fast path.
- `processor/pipeline-runtime`: the extend flattens its bound group in place and serves bound nodes
  as ranges of one decoded batch.
- `common/vector-memory`: range selection on a chunk.
- `benchmark/perf-harness`: instructions per bound node and per edge as a recorded fact.

## Impact

- `storage` (RelTableScanState, Column decode, CSR groups), `processor` (ScanRelTable, flatten),
  `common/vector` (slice views over a decoded window), `benchmark` (instruction counts), the
  remote kit (gate cells).
