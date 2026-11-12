# Proposal

Depends on: 117-add-exists-and-count-subqueries (mark joins and its P2 placeholder decision);
124-5-restore-native-join-order-parity (so the rewrites see native-shaped plans).

## Why

Change 117's design (P2, `archive/2026-11-09-117-add-exists-and-count-subqueries/design.md:181`)
kept the anti-edge chain count as a placeholder "until a measured q9 gap asks for it". Change
124.1 measured that gap and the matching one for q1, on AWS `c7i.4xlarge` at LSQB SF1, warm
medians, with all checksums equal:

| Query | Native, 1 worker | Ladybug4j, 1 worker | Gap | Native operator |
|---|---|---|---|---|
| q1 | 0.171 s | 252.8 s | 1,477x | `COUNT_EXTEND_CHAIN` |
| q9 | 0.118 s | 99.4 s | 842x | `COUNT_ANTI_EDGE_CHAIN` |

- **Native q1.** One `COUNT_EXTEND_CHAIN` over 7 hops keeps a path count per node offset for each
  hop and reads each edge once, so it never builds a path.
- **Ladybug4j q1.** It enumerates 221.6 M paths. The last two hops are 443 M single-row lookups,
  81 % of its time, and one morsel of 71 `TagClass` rows serializes the whole query.
- **q9.** Native counts by arithmetic. Ladybug4j probes a mark join 72 M times and extends
  1.596 B rows.

The placeholders are `CountRelTableOptimizer.java:20-29,72-77`, and the main spec "Direct
relationship count" names them as placeholders. Without the two rewrites, the LSQB geomean gap is
45x; without q1 and q9 it is about 9x. No change in the order table owns them.

## What Changes

- **Extend chain.** Port native's count extend chain rewrite and operator. A keyless `COUNT(*)`
  over a linear chain of single-label extends without filters or projected properties becomes a
  per-hop vector of path counts by node offset, summed at the end. The vectors are leased from the
  memory manager, and the operator splits its work into morsels by source offsets.
- **Anti-edge chain.** Port native's count anti-edge chain rewrite and operator for the q9 shape:
  a two-hop chain, a negated closing edge, an internal-ID inequality, and a further hop.
- **Trace.** The pass reports each rewrite or the condition that declined it. The remaining
  placeholder variants (degree, reachable, active-bound, sorted-offset, constant `SUM`) stay
  disclosed.
- **Tests:**
  - unit tests over in-memory graphs with hand-counted paths, including multi-edges, self-loops,
    and empty hops;
  - the existing q9-shaped scenario, now asserting the rewrite;
  - an allocation-budget test for the per-hop vectors.

## Non-goals

- Other count variants.
- Code generation for these operators.

## Capabilities

### New Capabilities

None.

### Modified Capabilities

- `optimizer/graph-aware`: "Direct relationship count" covers the extend chain and anti-edge chain
  rewrites.

## Impact

- `optimizer/.../CountRelTableOptimizer.java`, a new physical operator (or two) in `processor`,
  the physical mapper, `EXPLAIN` names, and tests.
- `support-matrix.json`: the operator entries for `COUNT_EXTEND_CHAIN` and
  `COUNT_ANTI_EDGE_CHAIN` move from placeholder to implemented.
