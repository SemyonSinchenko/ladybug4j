# Proposal

## Why

The stage-13 planner follows the native v0.21.1 plan shape. Neighbour node properties arrive through `HashJoin(nbr._ID)` with a `ScanNodeTable(nbr)` build side, and cycles close with a multi-key `HashJoin` or an `Intersect`. Nearly every benchmark query filters on a neighbour property (`pl.name`, `t.name`, `o.name`, …), so nearly all 30 reference plans contain hash joins.

The roadmap nevertheless left hash join without an executing stage: the README called "generic broad hash join" a placeholder, the physical runtime proposal (stage 19) does not list it, and stage 22 keeps "broad hash join" as a placeholder. Native SIP is attached to these joins too (`acc_hash_join_optimizer`, `SemiMasker`). Without an executing ID-keyed hash join, the benchmark plans cannot run, and SIP — one of the main native work-avoidance mechanisms — has no producer.

This change makes the benchmark-required hash join explicit and narrow: equi-joins on node internal IDs, with semi-mask SIP. Generic value-keyed joins stay a placeholder.

## What Changes

- **Physical mapping.** Map logical `HashJoin` with `INNER` join type on one or more node internal-ID keys to native-shaped `HashJoinBuild` (sink) and `HashJoinProbe` (streaming operator) contracts. The build pipeline is a dependency of the probe pipeline. Other join types and non-ID keys fail at mapping with the stable unsupported-feature diagnostic before execution.
- **Build side.**
  - Workers build local partitions keyed by `(tableId, offset)` from SoA ID buffers.
  - Combine and finalize publish one immutable probe structure.
  - Payload columns are stored in off-heap fixed-width and byte-string buffers accounted by the memory governor, with no per-row Java objects.
  - Duplicate keys and multi-key (cycle) builds follow native semantics.
  - Build state is released exactly once on success, error, and cancellation.
- **Probe side.** Probe preserves selection, multiplicity, and factorization: matches for an unflat probe group are emitted as a factorized domain rather than repeating probe payload. Flattening happens only where the native schema rule requires it (multi-key or non-unique build), and every flatten is counted. Cycle closure compares both keys.
- **Semi masks (SIP).**
  - Implement `SemiMasker` as a build-side producer of per-node-table offset masks. Use a dense offset bitmap over node-group-aligned words; if measurement justifies it, use a compressed variant behind the same contract.
  - Masks are consumed by node-table scans before property I/O (skipping empty node groups and ranges) and by CSR extend as a neighbour filter.
  - Mask direction and threshold come from the stage-14 SIP fields chosen by the stage-17 optimizer. The physical layer never invents SIP on its own.
  - Masks are complete before any consumer starts, through the pipeline dependency.
- **Accounting and diagnostics.** Report build rows, table bytes, probe rows, matches, flattened rows, mask density, and node groups/pages skipped through the stage-19 profiler. `EXPLAIN` shows the join keys, build/probe sides, and SIP direction.
- **Tests.** Differential tests against the stage-13 interpreter and native fixtures: empty build, empty probe, duplicate keys, multi-key cycles (query-30 shape), factorized probe, mask-skipped groups, multiple workers, failure/cancellation cleanup, and memory-limit failure.

## Non-goals

- No joins on non-ID keys, outer/mark/semi/anti joins, or spilling. They remain placeholders with stable diagnostics.
- No codegen of build/probe internals. Stage 21 may fuse key and hash computation feeding the sink, but never the table mutation itself.

## Acceptance

Every benchmark reference plan containing `HashJoin` executes through scalar physical pipelines with results identical to the interpreter and native fixtures. SIP-enabled plans show measured scan and expand work reduction against the same plan without masks. Lease, pin, and governor balances return to baseline on every path.

## Capabilities

### New Capabilities
- `processor/id-hash-join`: Native-shaped ID-keyed hash join build/probe and semi-mask SIP producers and consumers.

### Modified Capabilities
- `processor/pipeline-runtime`: Build→probe pipeline dependencies and mask-consuming scan/extend sources.

## Impact

Makes the benchmark plan shape executable without changing the planner's native fidelity. Stage 22's blocking operators and stages 23–24 rely on it. The README placeholder statement narrows to generic value-keyed hash join.
