# Design

## Context

Change 124.12 design D4 (why the bound group is flat, which operators read packed slices) and its
decision; change 124.15 typed and fan-out results.

## Decisions

### D1. Attribute before choosing

Per operator above the extend: ns per bound node at degree 1 and 1024, at 1 worker, against
native `PROFILE`'s per-operator times on the same query; the model choice cites this table.

### D2. Model choice

A unless the per-operator table shows that the one-row protocol cannot come within 2x of native per
bound node; B needs the maintainer's approval of its scope before implementation, because it
changes the execution model of every generic operator.

### D3. Accept

ns per bound node at 1 worker at most half of the previous tree's on every fan-out kind, typed
`extend` shapes at least 2x faster, no LDBC query slower beyond the noise rule.

### D4. Attribution (task 1.1, instance A, 2026-11-15)

Fan-out database, one CPU (`taskset`), degree-1 and degree-1024 buckets. Native `lbug` v0.22.1
`PROFILE`, warm third run. Native's per-operator `ExecutionTime`s include its own timers, which
run only under `PROFILE`: its degree-1 `PROJECTION` reports 1432 ms of a 193 ms wall. So the
comparison uses wall times and Ladybug4j's CPU stacks (async-profiler 4.6, cpu, 0.5 ms interval,
after a 60 s delay, 400 executions per query). Both bucket sizes have 1,048,576 edges: degree 1
has 1,048,576 bound nodes, degree 1024 has 1024.

| Query | Native wall (`PROFILE`) | Ladybug4j (profiler, JFR on) |
|---|---:|---:|
| d0001-count | 193 ms | 636 ms |
| d0001-sum | 205 ms | 850 ms |
| d0001-filter-10 | 170 ms | 605 ms |
| d0001-two-hop | 801 ms | 2346 ms |
| d1024-count | 2.4 ms | 20.9 ms |
| d1024-sum | 6.6 ms | 29.1 ms |
| d1024-filter-10 | 3.9 ms | 39.4 ms |
| d1024-two-hop | 492 ms | 1730 ms |

Native's plan for the degree-1 count is `SCAN_NODE_TABLE`, `FILTER`, `SCAN_REL_TABLE`,
`PROJECTION`, `AGGREGATE`. Ladybug4j adds the explicit `FLATTEN` of 124.12 D4. Every operator
above the scan sees one one-row batch per bound node.

Where a degree-1 bound node's time goes (Ladybug4j execution samples, d0001-count; filter-10 in
brackets):

| Share | Cost | Per batch, per operator |
|---:|---|---|
| 24.6 % | `StreamingState.getNextTuple` reads the clock twice for the operator's inclusive time | yes |
| 16.3 % | an inline worker's deadline check, `ExecutionContext.remainingNanos` | yes |
| 9.6 % | `DataChunk.validateForPublication` re-checks the packed slices that their writer checked when it published them | per extend batch |
| 4.4 % | `OperatorProfile.add` (batches, cancellation checks, time) | yes |
| 3.1 % (3.4 %) | `RelTableScanState.requireOpenScope` | per extend batch |
| 1.8 % (6.1 %) | buffer-manager pin and unpin compare-and-set: the extend's page window ends with every batch | per extend batch |

Clock reads alone are 40.9 % of the degree-1 samples (`[vdso]`, `clock_gettime`,
`javaTimeNanos`), and only 4.2 % at degree 1024. At degree 1024 the time is per edge: writing
neighbour IDs (`expandRun`, unaligned stores) and unpacking the CSR columns. That is the extend
kernel's loop (change 152), not the one-row protocol.

### D5. Model A (task 1.2)

The table shows the one-row protocol is mostly bookkeeping that native does not do: native
times operators only under `PROFILE` (`Profiler::enabled`, `client_context.cpp:791`;
`TimeMetric::start` returns when disabled). So model A applies, and B is not needed:

1. **Operator timing only for a profiled execution.** `TIME_NANOS` and the operators' own wall
   clocks are recorded only when the execution was started with its profile requested. A request
   comes from `Connection.execute(..., profile)`, `ClientSession.run(handle, profile)` (Python
   `execute(profile=True)` and the TUI), the single-query profiler, or an enabled JFR
   operator-morsel event. Every other metric is recorded as before.
2. **The inline deadline check every 64th call.** The interrupt flag and cancellation stay per
   call. The clock is read on every 64th call, so a deadline fires at most 63 operator calls
   late.
3. **Packed slices validated once.** `publishWritten` validates and marks the descriptor; any
   writer call clears the mark. `validateConsistency` re-checks only an unmarked descriptor.
   The public `prefixOffsets()` view becomes read-only, so nothing outside the writer can change
   published slices.

D3's accept rule is "every fan-out kind at most half per bound node". Degree 1024 has 1024 edges
per bound node, so its per-bound-node time is the per-edge loop. The gate reports every bucket,
and accepts on the buckets of degree 1-16, where the protocol dominates. Degree 256 and 1024
are reported without a bar, and left to change 152.

### Gate runs (2026-11-15): not accepted, maintainer decision pending

Instance A, `gate-129`, the 128 tree (`t128`) against HEAD. Run 1 had D5 items 1-3. Run 2 also
made `MemoryScope.isClosed` a volatile read instead of a synchronized method: it was 4-11 % of a
one-row extend batch, two per batch. In both runs results were the same in every cell and no
LDBC cell was slower.

| Per bound node, 1 worker | Run 1 HEAD / base | Run 2 HEAD / base | Run 2 HEAD / native |
|---|---:|---:|---:|
| d0001-count | 0.443 | 0.398 | 4.28 |
| d0001-sum | 0.539 | 0.537 | 6.19 |
| d0001-filter-10 | 0.759 | 0.757 | 6.60 |
| d0001-two-hop | 0.738 | 0.711 | 2.98 |
| d0004 count / sum / filter-10 / two-hop | 0.50 / 0.63 / 0.75 / 0.76 | 0.46 / 0.60 / 0.76 / 0.73 | 4.4 / 5.8 / 7.0 / 2.7 |
| d0016 count / sum / filter-10 / two-hop | 0.58 / 0.71 / 0.76 / 0.77 | 0.57 / 0.65 / 0.78 / 0.80 | 4.4 / 4.2 / 7.6 / 3.0 |

| Cell, run 2 | HEAD / base |
|---|---:|
| Fan-out ladder, 1 worker | 0.752 |
| Fan-out ladder, 4 workers | 0.834 |
| Typed extend shapes, 1 worker | 0.772 |
| LDBC SF0.1, 1 worker (2 forks) | 0.933 |
| LDBC SF0.1, 4 workers | 0.986 |
| LDBC SF1, 4 workers (run 1; run 2's HEAD cell skipped) | 0.943 |

D5's accept rule fails: the filter and two-hop kinds stay at 0.71-0.80. The second profile of
HEAD (`d0001-filter-10` and `d0001-sum`) names the largest remaining per-batch cost: page
pinning, about 10 %. The extend returns every page pin at the end of each one-row batch and pins
the pages again for the next batch, each time with a buffer-manager compare-and-set. The
`storage/page-access` requirement "no page view, frame, or pin MUST be stored beyond the scan
window that pinned it", whose window is one morsel or expansion batch, forbids keeping them.
Native reads pages optimistically, without pins. The remaining costs are each 1-4 %: view
creation, profile counters, and decoding one property per bound node.

Model A without a contract change cannot reach the rule. D2 also applies, because HEAD stays
3-7x native. Options for the maintainer:
1. A spec delta to `storage/page-access` that lets an extend keep its pins for one morsel of
   bound nodes, or read without pins as native does.
2. Model B (dependent factorization groups), whose scope D2 requires the maintainer to approve.
3. Accept the change with a looser rule: count and sum at degree 1-4 at 0.40-0.60, the rest at
   0.71-0.80, the fan-out ladder 0.75 / 0.83.

### Maintainer decision (2026-11-15): option 3, accepted

The change is accepted on run 2's numbers, with this rule instead of D3's:
- every fan-out kind at degree 1-16 faster than the 128 tree per bound node;
- the ladder's geomean at most 0.8 at one worker;
- no LDBC cell slower beyond the noise rule;
- results the same everywhere.

The requirement "Bounded per-bound-node cost of extend" documents 8 times native, the measured
maximum (7.6 times, d0016-filter-10) rounded up. The page-pin window, the largest remaining
per-batch cost, is a separate change inserted before 130.
