# Proposal

Depends on: 102-add-java-benchmark-runner, 47-add-ldbc-sf01-dataset-and-profiles.

## Why

The project's thesis has two halves (see `openspec/README.md`, "Research thesis"):
- the same performance class as native Ladybug on join-heavy graph workloads such as
  LDBC;
- faster than native Ladybug on predicate-heavy and temporal graphs.

The second half rests on a hypothesis about native Ladybug that has never been
measured. Timestamped edges conflict with the CSR and factorized-join model in three
ways:
- **H1, window predicates:** CSR orders a node's adjacency by insertion. It does not
  order it by edge timestamp, and as far as is known it keeps no per-node statistics on
  relationship properties. A time-window predicate on an edge therefore decodes and
  tests every edge of every bound node.
- **H2, multi-edge predicates:** a predicate relating two edges of one pattern (for
  example `t2.ts > t1.ts AND t2.ts - t1.ts < INTERVAL('1 hour')`) cannot be pushed into
  either extend. It runs after the second extend, over the flattened product of both
  adjacency lists. The flattening breaks factorization exactly where it would help.
- **H3, time-respecting paths:** native recursive patterns accept only predicates that
  test each edge or node on its own (`(r, n | WHERE …)` in `iC_RecursiveComprehension`).
  A pairwise condition between consecutive edges, such as increasing timestamps, can
  only be written as a quantifier over `rels(p)` after the paths are enumerated. Its cost
  then grows with all paths up to the bound, not with the paths that satisfy the
  condition.

If native Ladybug is not slow on these shapes, the second half of the thesis has no
target. This must be known before any Java work aims at it. Native timings need no Java
support, so this change can measure native Ladybug now, while Ladybug4j still reports
most of the queries as `unsupported`.

## What Changes

- **Facts at the tag**, recorded in `fixtures/native-v49/provenance/` with source
  locations:
  - adjacency order inside a CSR node group after `COPY` and after checkpoint;
  - whether any relationship-property statistics or zone maps exist and are used;
  - the native plan shapes for H1–H3 (`EXPLAIN` output), including where the
    multi-edge predicate runs and whether the recursive plan enumerates paths before
    the quantifier filter.

  These facts confirm or reject H1–H3 at the source level. A rejected hypothesis is
  recorded as rejected, and the matching query class stays in the workload as a control.
- **Dataset:** a deterministic, seeded generator for a temporal transaction graph,
  under `benchmark/harness/`, with a pinned seed, scale parameter and checksums. It is
  built with the pinned `lbug_cli` exactly like the change 47 dataset.
  - **Schema:**
    - nodes `Account`, `Person`, `Company`, `Merchant`;
    - relationships `Transfer` (`ts TIMESTAMP`, `amount DECIMAL(18,2)`,
      `currency STRING`, `channel STRING`), `Owns`, `SignedIn` (`ts`), `Withdraw`
      (`ts`, `amount`).
  - **Shape:** heavy-tailed degrees, many parallel edges between the same pair of
    accounts, and a few planted patterns: fan-in and fan-out bursts, relay chains with
    increasing timestamps, structuring just below a threshold, cycles inside a time
    window. The planted patterns make result counts non-trivial at every scale.
  - **Scales:** a small one for local runs, and larger ones that only the maintainer
    builds.
  - `design.md` decides whether the LDBC FinBench datagen (Apache-2.0) is used instead
    or in addition, taking licence, determinism, toolchain weight and size into
    account. The generator is the default because it runs without Spark.
- **Queries** in `benchmark/harness/workload/temporal/`, every one in Cypher that native
  `v0.22.1` accepts:
  - **Class A, scan and window predicates (H1):**
    - windowed sums and counts per account, e.g. `t.ts >= $from AND t.ts < $to AND
      t.amount * $fx > 10000`;
    - structuring counts grouped by `date_trunc('day', t.ts)`;
    - velocity, e.g. `t.ts - a.createdAt < INTERVAL('7 days')`;
    - risk scores with `CASE`.
  - **Class B, multi-edge predicates (H2):** relay pairs over two hops with time-gap and
    amount-ratio conditions, and fan-in within a window.
  - **Class C, time-respecting paths (H3):** paths of length 2 to 4 with increasing
    timestamps and a total time window, written with `all(... rels(p) ...)`. Each comes
    in an existence form, a counting form and an endpoint form.
  - **Controls:** the same patterns without the temporal predicates, so the predicate's
    cost can be separated from the traversal's.
- **Native runner:** a script in the dataset tooling that runs a query file on the
  released `liblbug` `v0.22.1` (C API through `ctypes`) with the change 102 protocol:
  - one open, warm-up, N measured runs, and a separate cold run;
  - full drain, row count and checksum;
  - output in the change 102 JSON schema with `engine: native`.

  It runs only on demand through a `make` target, never in `check`, and has explicit
  timeouts. Native results captured from the exact query text become the expected
  values of a small compatibility set for these queries.
- **Baseline report** in `design.md`, single-threaded and multi-threaded, on the small
  scale and on one larger local scale:
  - for every query: native time, rows, and its scaling as the scale grows;
  - for class C: time against path-length bound, to show whether native cost follows
    the enumerated paths (H3) or the valid paths;
  - the same LDBC SF0.1 regression queries timed natively, for the LDBC half of the
    thesis.

## Non-goals

Any Java support for these queries; heavy scales run by agents; comparison plots.

## Capabilities

### New Capabilities
- `benchmark/temporal-workload`: the generator, its pinned outputs, the query classes,
  the native runner and its result schema.

### Modified Capabilities
- `benchmark/perf-harness`: the native engine in the runner result schema.

## Impact

`benchmark` (Python harness and resources), `fixtures/native-v49/provenance/`, `Makefile`.
No support-matrix entry changes status.
