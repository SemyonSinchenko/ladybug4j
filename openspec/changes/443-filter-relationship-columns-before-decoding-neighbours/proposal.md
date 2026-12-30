# Proposal: Filter relationship columns before decoding neighbours

Status: draft stub, from the maintainer's question whether a one-hop pattern with an edge filter
should run as a flat edge-table scan with pushdown, as in DuckDB/duckpgq (2026-12-30). Needs
attribution on AWS; not implemented; unplaced.

## Why

A one-hop pattern is always planned as a node scan feeding `SCAN_REL_TABLE`. A predicate on a
relationship property is pushed into the extension (`predicates=[...]`, `predicateOnly`), and the
engine has no operator that scans a relationship table as a flat edge list. The maintainer expects
duckpgq to win one-hop queries with edge filters, because there they are a column scan with
pushdown. duckpgq numbers for these queries are not measured yet.

`custom/temporal` a12 (`MATCH (:Account)-[t:Transfer]->(:Account) WHERE t.amount >= 19980 AND
t.amount < 20000 RETURN count(*), sum(...)`, 0.1 % of 10 M transfers). On the laptop, temporal-medium,
12 workers, one profiled warm run (attribution only; the clock was throttled, best of 8 varied
20-38 ms between runs):

    SCAN_NODE_TABLE Account                  output_rows=1,000,000
    SCAN_REL_TABLE Transfer fwd, flatBound   self=266 ms CPU, batches=6,946, flattened_rows=1,000,000,
                                             bytes_decompressed=170,625,498, bytes_copied=34,779,472,
                                             predicate_rows_dropped=10,026,692, output_rows=10,102

Per-bound-node batching is not the cost here: bound nodes without a surviving edge emit no batch, so
only 6,946 batches leave the scan. The cost is decoding every edge: about 17 bytes decompressed per
edge (the amount and the neighbour ID of all 10 M edges), about 26 ns of CPU per edge, then 99.9 %
dropped. A column scan wins this query by late materialization (filter `amount`, then read other
columns only for survivors) and by skipping blocks on min/max statistics, not by being a table scan.

Node-table scans already do both: `ChunkedNodeGroup::scan` at `v0.22.1` checks the chunk zone map
before any page read and may read predicate columns first, and the port follows it
(`fixtures/native-v49/provenance/node-columns-wire-facts.md`). Whether relationship column chunks
carry usable per-segment statistics at `v0.22.1`, and whether the relationship scan reads predicate
columns first, is to verify at the tag.

## What Changes (candidate, in order)

1. Inside `SCAN_REL_TABLE`: evaluate the pushed predicates on the relationship property columns first
   and decode the neighbour IDs (and the remaining projected columns) only for the surviving
   positions, as one selection per window of edges. No planner change; applies to every selective
   extension, including those from filtered or masked bound nodes. Generated and interpreted paths
   stay one definition (the predicate kernels of the extension).
2. Skip relationship column segments whose statistics prove a pushed predicate false, with native's
   zone-map semantics (`checkZoneMapSwitch`), if the statistics exist and are verified at the tag.
   Large for selective ranges on sorted or clustered columns (for example time columns written in
   order), near zero for random values such as this dataset's amounts.
3. A node-group mode of `SCAN_REL_TABLE`: when the bound side is an unfiltered, unmasked scan of every
   node of the table, serve a node group's edges in full batches, the bound ID synthesized from the
   CSR offsets, instead of one bound node per batch. This is the "flat edge scan" as a planner choice
   of the existing operator over the same storage. It matters for low-degree relationships and
   overlaps change 438 (implemented: the opt-in `ToOneExtensions` rule writes a to-one neighbour
   into the bound group without one-row batches; see `openspec/history/decisions.md`) and draft 474
   (variable-width to-one properties); the designs share the decision.

A separate flat edge-scan operator is not proposed: items 1-3 cover its advantages without a second
reader of relationship storage.

## Gate

AWS c7i, cpuidle C1E/C6 disabled, 1 and 8 workers, four rounds, a HEAD-vs-HEAD twin:
`custom/temporal` a11-a14 and the window queries (a01-a03, a07) on temporal-medium and temporal-sf10,
with duckpgq and native in the same session for a11-a13; LDBC SF1 and LSQB SF1 as regression suites
(no geomean worse than base beyond the twin's noise). The attribution of item 1 (bytes decompressed
and CPU per edge before and after) comes first; items 2 and 3 are measured separately.

## Open questions

- Whether a window of edges inside one bound node's list is the right selection unit, or the whole
  CSR range of a morsel of bound nodes.
- Whether item 3 is better decided by the planner (unfiltered bound side) or per morsel from the
  observed edges per bound node.

## Capabilities

processor relationship scan, storage relationship column decoding (and statistics, item 2), planner
(item 3); decided in the design.
