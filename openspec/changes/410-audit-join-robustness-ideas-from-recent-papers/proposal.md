# Proposal: Audit join-robustness ideas from five recent papers

Status: draft stub from the maintainer's request of 2026-12-28. The items are audits first. Each
item that survives its audit may split into its own change; an item whose audit finds nothing to
gain is closed with its numbers.

Sources:

- [DHJ] Birler, Kemper, Neumann, "Robust Join Processing with Diamond Hardened Joins", PVLDB 17(11),
  2024 (Umbra).
- [SJ] He, Zhao, Frisk, Yang, Kristensen, Koutris, Yu, "One Join Order Does Not Fit All: Reducing
  Intermediate Results with Per-Split Query Plans", arXiv 2510.25684, 2025 (SplitJoin).
- [NAV] Mulder, Fletcher, Yakovets, "Optimizing Navigational Graph Queries", arXiv 2406.05417
  (AvantGraph).
- [LC] Groß, ten Wolde, Boncz, "Adaptive Factorization Using Linear-Chained Hash Tables", CIDR 2025
  (DuckDB).
- [LP] Zhang, Mayer, Abo Khamis, Olteanu, Suciu, "LpBound: Pessimistic Cardinality Estimation using
  ℓp-Norms of Degree Sequences", arXiv 2502.05912, 2025.

## How the papers' numbers transfer

The headline gains come from workloads built around large n:m intermediates, such as the CE
benchmark's `count(*)` pattern queries, skewed SNAP graphs and synthetic triangle sets. They are
measured against engines with no graph-native operators. Ladybug4j already has CSR extensions,
semi masks, intersections, factorized chunks, weighted builds, count rewrites, degree moments and
closure samples. Two numbers in the papers apply directly:

- [DHJ] section 5.2: on JOB and LDBC SNB BI SF10, lookup & expand, Bloom-filter SIP and eager
  aggregation gave no significant gain; only the hash-table layout did.
- [SJ] section 6: on the unskewed USPatent graph, splitting changed nothing.

Nothing here transfers as a number. Each item is re-measured on Ladybug4j against the same tree,
with a HEAD-vs-HEAD noise cell.

## What Ladybug4j already has (no work proposed)

- **Seeding a closure from its surrounding pattern** ([NAV] section 3): semi masks on recursive
  extensions' input and output nodes (`RECURSIVE_EXTEND_INPUT_NODE`,
  `RECURSIVE_EXTEND_OUTPUT_NODE`). This covers [NAV]'s exterior and interior seeding for one
  closure.
- **Non-strict eager aggregation in a build** ([DHJ] section 3.6), only for walks: rules spec
  "Weighted join builds over weighted walks". A hash-join build stores each tuple once, with its
  multiplicity as a weight.
- **Exact two-hop degree products** ([LP] Eq. 14 bounds them by ℓ2 norms): the opt-in
  `DegreeMomentEstimates` computes the sum of products per node table. For one shared node this is
  exact, so it is tighter than the ℓ2 bound.
- **Worst-case optimal intersections** ([DHJ] section 3.5 Expand3, [LC] section 2): `processor/
  intersect` and the cost-model requirement "Intersection candidates".
- **Skewed single-key join estimates**: none. Change 322 traced the lsqb-q3 skew it was opened for
  to a closed-intersect estimate defect and built no skew estimate. Items 4 and 5 below are
  candidate methods, should a skewed join turn up again.

## Why, and what changes

### 1. Collapse duplicate build keys into weights ([DHJ] section 3.6; [LC] section 2)

[DHJ] aggregates eagerly while building the hash table, merging the group-by into the build so
nothing extra is materialized; it calls this a low-risk form of eager aggregation. [LC] lets a
probe emit a pointer to a key's chain instead of expanding it. `COUNT` and `SUM` over inputs that do
not depend on the build then multiply by the chain length. Per-chain partial aggregates are cached
once per key: 17.6x on [LC]'s microbenchmark with caching, 1.25x without. In Ladybug4j a build is
weighted only over a weighted walk, and it stores tuples, not keys. A key-only build, whose
payloads nothing above reads and whose consumers honour multiplicity, could store one entry per key
with the summed weight. The probe would then emit one match per key.

- Audit: across the LDBC, LSQB, FinBench and SNB corpora, count the hash joins whose build payloads
  are never read and whose consumers honour multiplicity. Reuse the look-through set of
  `WeightedRecursiveWalks`. For each, record the build's rows per distinct key.
- If such builds exist with high duplication, collapse them by key in the build, gated per join by
  plan facts. This is the low-risk form of 407 item 5 (aggregate push-down); decide the two together.
- Cached partial aggregates ([LC]) only if the audit finds a `SUM` or `MIN`/`MAX` over build
  columns whose group key does not depend on the build.

### 2. Lookup before expand ([DHJ] sections 3.1-3.4, 4)

[DHJ] splits a hash-join probe into Lookup (find the first match; shrinking) and Expand (iterate
the matches; growing). The optimizer reorders Lookups. Expands go as late as a join predicate
allows (`computeBoundary`), except an `earlyExpand` that cardinality estimates allow. Ladybug4j's
semi masks already do a lookup before expanding, for node-ID keys. They don't cover two cases: a
growing join on a non-ID key, and checking every available build for a match before any of them
expands.

- Audit: from profiles of the corpora, list the queries with a diamond shape: an intermediate
  larger than both the inputs and the output by 10x or more. Exclude those that count rewrites
  already handle.
- Close the item if the list is empty, as [DHJ]'s own SNB BI result suggests it will be. Otherwise
  prototype the case the list shows, not the full framework.

### 3. Size-ordered, transitive semi masks ([DHJ] section 4.1)

[DHJ] builds a filter on every hash-table build. Builds run smallest input first, and each filter
restricts every larger input it reaches, in a predicate-transfer order. Ladybug4j masks between the
two sides of one join (`Semi-mask SIP selection`, `Semi-mask targets`).

- Audit: count the scans and extensions left unmasked even though a mask on an equal node key
  exists elsewhere in the plan, reachable through a chain of join keys. The path-property builds
  were one such case until change 408.
- If found, propose transitive mask targets with their ordering.

### 4. Pessimistic bounds from ℓp norms of degree sequences ([LP])

CSR offsets give each relationship table's per-direction degree sequence, so ℓ1 to ℓ10 and ℓ∞ norms
cost one pass at statistics time and a few longs per direction. [LP]'s closed forms for
Berge-acyclic patterns (`LP_Berge`, under 2 ms in [LP]) and its flow form for cycles (`LP_flow`,
under 70 ms) bound a join's size from above. Its predicate handling via most-common values and
histograms needs per-value statistics that Ladybug4j does not collect.

- Audit: record the true intermediate sizes of the LSQB and SNB plans (including the lsqb-q3
  country join of change 322) and compare three q-errors: native's estimate,
  `DegreeMomentEstimates`, and
  the ℓp bound.
- If the bound wins on chains longer than two hops, on cycles or on skewed single keys, cap
  estimates at it as an opt-in estimator. [LP] reports that upper bounds can hurt cheap queries, so
  gate on the whole corpus.

### 5. Heavy/light splits with a join order per split ([SJ])

[SJ] splits a skewed join key into light and heavy values. The threshold is an h-index cut over the
sorted degrees, not √N, and no split is made when `deg1/Δ1 ≤ K ≤ Δ2`, with Δ1 = 5 and Δ2 = 240.
Each part gets its own join order and the results are unioned. Co-splits filter the partner
relation by the other side's keys. In Ladybug4j the heavy set would be a node mask from CSR
degrees, and a split plan a union of masked subplans.

- Audit: compute the degree skew of every relationship table direction in the LSQB and SNB
  datasets.
- Only if skew crosses [SJ]'s thresholds on a cyclic corpus query whose plan loses: compare a
  hand-written split (two masked queries, unioned) with the intersection plan.

### 6. Run-time choice from build-side facts ([LC] section 3)

[LC] defers the choice between a worst-case optimal and a binary plan to run time. It uses facts
sketched during the hash-join build: rows, HLL distinct keys, average chain length and skew. A
nine-node decision tree, or one heuristic (minimum average chain length, cut at 5.54), recovers
most of the best-possible speedup: 1.27x of 1.3x on base tables. Ladybug4j chooses intersections at
plan time. The id-hash-join requirement "SIP decided only by the plan" fixes SIP at plan time.
`AdaptiveConjunctOrder` is the precedent for a run-time choice.

- Audit: for the LSQB intersection plans and their binary alternatives (forced through rule
  configuration), measure the build chain lengths and the win or loss.
- Only if a plan-time estimate cannot predict the winner while a build fact can, propose a
  run-time switch with its spec change.

### 7. Stacked seeds for several closures ([NAV] section 3.2.1, section 4.3)

[NAV] seeds several closures from one seeding relation, each seeded result narrowing the seed of
the next. Its heuristics choose which endpoint to free (h1) and order closures by estimated size
(h2).

- Audit: find corpus queries with two or more recursive extensions over related seeds, and check
  whether the second is masked by the first's result. Overlaps 407 item 8; change 408 already
  masks path-property builds by the paths.

### Out of planner scope, recorded for a processor change

[DHJ]'s dense collision lists ("unchained" table) and [LC]'s linear-chained table with a 15-bit
salt and a collision bit are the only [DHJ] optimizations that improved JOB and SNB BI SF10. [DHJ]
reports about 5% on TPC-H. Ladybug4j's join table chains entries (id-hash-join requirement
"Flat-key probes load chain heads per flatten run"). Measure probe misses and chain-head loads on
profiles before proposing a change.

## Capabilities

### Modified Capabilities
- Possibly `optimizer/rules`, `optimizer/cost-model`, `processor/id-hash-join`,
  `processor/hash-table`, per item that survives its audit.

## Impact

Audits use scratch tools only. Code changes come with the changes the audits split off.
