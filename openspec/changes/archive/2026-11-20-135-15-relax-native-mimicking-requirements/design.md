# Design

## D1. What parity means from now on

Binding parity contract with native `v0.22.1`:
1. the native storage format: decoding, validation and rejection, unchanged and fixture-tested;
2. for every query native answers: the same rows, values, nulls, result types and column names,
   except the queries of D2.4 whose answer in native depends on native's estimate order of conjuncts
   that may raise;
3. the error message text of an error both engines raise;
4. explicit placeholders for what is not implemented.

Native internals are defaults and oracles. A change may depart from one when its design records
why, and the requirement's guard still holds. Those internals are:
- evaluation order;
- which failing row is reported;
- plan shapes, pass order, estimates and join-order enumeration;
- hash values, counters and internal unique names.

Native defects (a result or an error that native itself accepts as a bug, or that depends on
batch composition or input order) are not copied. Each such divergence is recorded in the binder
corpus with intent `beyond-native` and in the owning requirement.

## D2. Evaluation, errors and predicate placement

Facts:
- Native `v0.22.1` evaluates the children of a function, and both operands of `AND`/`OR`, over every
  selected row (`expression_evaluator/function_evaluator.cpp:24-76`). Up to upstream PR #1558 it
  did the same for every `CASE` branch.
- Upstream fixed that for `CASE` after the tag. Ladybug4j's `CASE` already evaluates a branch only on
  its rows (scalar-engine "CASE error order", scenario "Unselected branch rows").
- Ladybug4j already short-circuits across filters: a later filter sees only the rows an earlier one
  kept (query-specific-simd, scenario "Later filter sees refined selection").

Rules:
1. **One semantics for all backends.** The row reference evaluator, the interpreted kernels and
   the fused stages evaluate the planned expression with three-valued short-circuit:
   - the right operand of `AND` is needed only where the left is `TRUE` or `NULL`;
   - the right operand of `OR` is needed only where the left is `FALSE` or `NULL`;
   - a `CASE` branch is needed only on its rows.
   - an operand of a function that returns one of its operands (`COALESCE`, and later `IFNULL`/`NULLIF`) is needed
     only where the earlier operands leave the result undecided. Native `v0.22.1` evaluates them all:
     `coalesce(t.id, 10 / t.x)` fails on a two-row batch although `t.id` is never null, and succeeds when the
     row is alone.

   A fallible operation SHALL raise only at rows where it is needed. Where it is computed is free:
   a backend MAY compute it at other selected rows too, speculatively, provided a failure there is
   discarded - no exception, no published result, no other effect. An error-free operation MAY be
   computed at any selected row.

   The rule is about observable errors, not about where code runs, so that generated stages stay
   dense: a fused division may run as one branch-free loop over every lane, record failing lanes in
   a mask, and raise only if a failing lane is needed. Guarded per-row branches (what the fused
   `CASE` emits today) satisfy the rule too; which form a stage uses is a measured kernel choice,
   not a semantic one. The implementation of this change guards; dense speculative evaluation of
   fallible nodes is left to a later codegen change.
2. **Same failure, same error across backends.** For one plan and one input, every backend fails
   on the same queries with the same error (node and row). The row reference defines which.
   Differential tests stay exact.
3. **Only error-free conjuncts move.** Every chain of filters has a reference order: the order in
   which the planned plan, before optimization, applies its conjuncts, lowest first. For the
   conjuncts of one `WHERE` placed at one operator it is their bound order, because the planner
   applies them in that order (`PlanBuilder.filters`).
   - A conjunct whose definition cannot fail MAY be reordered by estimates, pushed into scans and
     extends, fused into generated stages and pushed through deterministic projections, without
     regard to the reference order.
   - A conjunct that may raise SHALL raise only at rows where every conjunct that precedes it in the
     reference order, and is evaluable in its operator's output scope, holds (rule 1 lets a backend
     compute it elsewhere speculatively). It MAY be pushed
     down, owned by a scan or an extend, and fused with those predecessors into one generated stage
     (for example a filter fused into an extend kernel), as long as the predecessors apply there
     before it.
   - Estimates, costs and the equality-first tie-break order only the conjuncts this rule leaves free.

   Native is not the oracle here; it is inconsistent. Upstream issue LadybugDB/ladybug#1660
   (reported by the maintainer): `WHERE t.x <> 0 AND 10 / t.x > 1` works, because native splits a
   `WHERE` on `AND` (`bound_reading_clause.h:21`) into one Filter per conjunct
   (`append_filter.cpp:9-13`), so the division only sees rows the first filter kept; but
   `WHERE t.x = 0 OR 10 / t.x > 1` fails, because native evaluates both operands of `OR` over every
   row. The guard works by accident of plan shape, not by a rule. Native also re-chains the split
   conjuncts by estimate with equalities first (`filter_push_down_optimizer.cpp:400-422`), which by
   the same source reading can move a conjunct that may raise ahead of its guard (not run against
   the native binary). Ladybug4j copied that order (`FilterPushDownOptimizer.nativeOrder`/`reapply`)
   and is fixed with this change. Ladybug4j's own rule makes both #1660 queries succeed: `AND`
   splitting and `OR` short-circuit give the same answer.

   The point of the rule is fusion: native fuses nothing, so its order costs it nothing, while
   Ladybug4j wants to fuse filter expressions, `CASE` scores and `DECIMAL` arithmetic directly into
   scan and extend kernels. Fixing the semantics to the reference order with short-circuit makes
   every such fusion legal that keeps a conjunct that may raise behind its guards.
4. **Consequence.** Errors are defined by the query and its placement, not by estimates or by native:
   - a query that succeeds when its conjuncts apply in reference order succeeds under every
     placement; a placement may succeed where the reference order fails, when an error-free conjunct
     moved ahead removes the failing rows;
   - some queries that fail in native succeed in Ladybug4j: those whose only failing rows are rows
     the result does not depend on, and those where native's estimates moved a conjunct that may
     raise ahead of its guard (`beyond-native`);
   - a query that native answers only because its estimates applied a later-written conjunct that
     may raise before an earlier one that may raise can fail in Ladybug4j; the written order
     decides. This is the one exception to D1.2.

The error message text stays native's (D1.3). The reported row and node among several failing
ones is no longer a native contract.

## D3. Item list

Paths are relative to `openspec/specs/`; line numbers are from 2026-11-20.

| # | Requirement (spec:line) | Action |
|---|---|---|
| E1 | scalar-engine:184 "Eager native evaluation order and first error" | MODIFIED to D2.1-2: short-circuit; the scenario "No short-circuit" is inverted |
| E2 | scalar-engine:119 scenario "OR evaluates both operands" | inverted (`TRUE OR <fails>` is `TRUE`) |
| E3 | scalar-engine:583 "CASE error order" | MODIFIED: backends agree; "Unselected branch rows" kept |
| E4 | scalar-engine:643 "Cast error order", :344 list traversal error | MODIFIED: backends agree |
| E5 | query-specific-simd:136 "Evaluation order and first error", :458 "Fused CASE error order" | MODIFIED: same failure and error as the row reference; "Later filter sees refined selection" and "No partial publication" kept |
| E6 | kernel-emitter:109 "Deferred first-error protocol in fused stages" | MODIFIED: reporting order equals the row reference; no throw in loops kept |
| E7 | native-node-scan:645 "Scan predicates never change errors" | MODIFIED to D2.3: raising conjuncts MAY be owned behind their reference-order predecessors |
| E9 | graph-aware:172 "Filter pushdown" | MODIFIED to D2.3: estimates and the equality-first tie-break order only error-free conjuncts and conjuncts whose predecessors applied; new requirement "Only error-free conjuncts move" |
| E11 | query-specific-simd:465 "CASE forms that stay scalar" | MODIFIED: the first WHEN may hold fallible flat nodes; a short-circuit `AND`/`OR` is fused as a guarded `CASE` reading its left operand from the first WHEN; a fallible flat right operand stays scalar |
| E10 | native-node-scan:612 "Scan predicates with late materialization" | MODIFIED: a scan predicate that may raise is evaluated after its application-order predecessors |
| E8 | native-node-scan:627 "Scan predicates that keep most rows are sampled" | MODIFIED: node scans MAY own error-free predicates like extends; the sampling constants become policy |
| N1 | query-binding:1293 "A null WHEN value in a simple CASE is rejected" | MODIFIED: binds as `EQUALS(operand, NULL)` and matches nothing (`beyond-native`, upstream PR #1554) |
| N2 | hash-aggregate:127 scenario "NaN follows processing order" | MODIFIED: the `Float.compare`/`Double.compare` total order (numeric, -0.0 before 0.0, every NaN after +inf, a NaN result canonical), independent of input order and workers (`beyond-native`). Not the order-by key order: native's encoded floating key puts -0.0 before -inf (`fixtures/native-v49/provenance/floating-native-facts.md:150-155`), so `MIN(-1.0, -0.0)` would differ from native's -1.0 on a NaN-free input, against D1.2 |
| N3 | optimizable-plan:87 "Cost-aware join-order retention" | MODIFIED: past 16 keys, a strictly cheaper plan for a kept key still replaces it |
| P1 | graph-aware:20 "Native pass order" | MODIFIED: native order is the default; a change may reorder, repeat or insert passes; the semantic ordering constraints stay |
| P2 | graph-aware:97/:129 native estimation and cost | MODIFIED: native formulas are the default; replacements are recorded; saturation and determinism stay |
| P3 | graph-aware:551/:566, logical-query:165 native join order | MODIFIED: native transitions are the default enumeration; recorded native plans are guards ("no worse than native"); extra transitions allowed with measurements |
| P4 | graph-aware:451 "Filters stay above a WITH projection" | MODIFIED: MAY pass deterministic projections by substitution; never skip, limit, distinct or aggregate (group-key pushdown excepted) |
| P5 | logical-query:472/:490 recursive extend plan shape | MODIFIED: native shape is the default; another shape gives the same rows and multiplicities |
| P6 | pipeline-runtime:9 (and :422-432, :470-483) native physical counterparts | MODIFIED: physical operators return the same rows; a native counterpart is named where one exists |
| P7 | query-binding:362 (and :152, :452, :878, :1275, :1290) unique names in native ID order | MODIFIED: deterministic, unique and structural; no native ID order |
| P8 | hash-table:24, scalar-engine:243 native key hash | MODIFIED: native hash only for native-format index probes; execution tables use one shared hash definition per key type, which MAY differ |
| P9 | native-node-scan:696 "Scan predicate pass estimates" | MODIFIED: a documented estimate, which MAY differ from native's |
| P10 | native-node-scan:714 "Relationship property statistics stay physical" | MODIFIED: MAY feed estimates, join order and filter order; `EXPLAIN` shows it |
| P11 | kernel-emitter:124 "Plain Java generated stages" | MODIFIED: flavours are chosen once per batch from exact batch facts, including selection count, never per row |
| S1 | pipeline-runtime:1061 "Bounded per-bound-node cost of extend" | REMOVED (a gate number, not a requirement) |
| S2 | page-access:106 "Page-access mechanism is chosen by measurement" | REMOVED (one-off decision, recorded in the archive) |
| S3 | baseline:201, :216, :231 test-tier inventory | the inventory requirement is REMOVED; the rule against native processes in `check` and the scope of the compatibility suite stay |
| S4 | contract-surface:98-117, :323 per-change authorization diffs | REMOVED from the main spec; the hash test stays |
| S5 | perf-harness:580 "Noise rule for recorded numbers" | MODIFIED: numbers carry spread and a stability verdict; each gate states its acceptance rule; "kill criterion" removed |
| S6 | ladybug-contracts:97 execution-flow and codegen contracts | MODIFIED: fused stages, or kernels borrowed by a visible operator (extend, recursive extend, hash, aggregate, top-k) |
| S7 | ladybug-contracts:43 "State ownership classification" | MODIFIED: adds the statement-retained class; "consistently with native" removed |
| S8 | embedding:215, client-session:24 engine options | MODIFIED: `adaptive` listed; the Python default follows the engine default |

## D3.1 Renamed requirements and extra edits

OpenSpec rejects a MODIFIED block that drops or renames a scenario, also under RENAMED. A requirement whose name or scenario names would contradict its new text is therefore REMOVED and ADDED under a new name with its kept text and scenarios verbatim:

| Capability | Old name | New name |
|---|---|---|
| `expression/scalar-engine` | Eager native evaluation order and first error | Short-circuit evaluation and first error |
| `expression/scalar-engine` | Three-valued Boolean logic | Three-valued Boolean operators |
| `expression/scalar-engine` | CASE error order | CASE errors follow the row reference |
| `binder/query-binding` | A null WHEN value in a simple CASE is rejected | A null WHEN value in a simple CASE matches nothing |
| `binder/query-binding` | Expression identity and metadata | Expression identity and unique names |
| `processor/hash-aggregate` | MIN and MAX ordering | MIN and MAX total ordering |
| `processor/hash-table` | One native key hash | One key hash definition per key type |
| `storage/native-node-scan` | Scan predicates never change errors | Scan predicates keep conjuncts that may raise behind their guards |
| `project/baseline` | Permanent compatibility suite (with Test tier inventory and Semantic oracle area removed) | Permanent compatibility suite areas |
| `common/contract-surface` | Type support classes | Type support classes and status |
| `common/contract-surface` | Recursive list and array support admission | Recursive list and array admission |

Edits beyond the D3 lines, made for consistency:
- `binder/query-binding`: "Aggregate and grouping analysis" and "Subquery names" lose native ID-order clauses (P7). "Beyond-native corpus entries" also covers native defects, whose recorded native outcome is `bound` (N1). The "Cost-based join order" lookup-join scenario becomes "no more than native's cost" (P3).
- `main/client-session`: "Open options are validated first" lists five mode names (S8).
- `processor/hash-aggregate`: "Results independent of workers, partitions, and resets" and "MIN and MAX use the comparison definitions" follow N2.

Left for later changes:
- `storage/native-node-scan` "Extend owns its error-free predicates", scenario "A filter that may raise stays": change 135.16 rewrites it when extends own raising conjuncts.
- `processor/id-hash-join` "Join built on the shared hash table" and `processor/pipeline-runtime` "Distinct pipeline cut" still say "native" in passing; they bind nothing beyond P6 and P8.
- `tools/generate-binder-fixtures.py:364-373` requires a `native-failure` value from a fixed list for every `beyond-native` entry; none means "native answered with a defect". Task 3.1 adds one.

## D4. Considered and not changed

- `scalar-engine:196`, native message text: user-visible, kept (D1.3).
- `hash-aggregate:80`, `AVG` via 80-bit `long double`: user-visible bits, kept.
- `query-specific-simd:211`, interpreted default: still backed by changes 134 and 135; the change 151
  gate decides.
- `graph-aware:172`, filter ties keep native order: a harmless deterministic tie-break.
- `recursive-runtime:195`, the ACYCLIC end-node rule: user-visible and pinned by native tests; check
  upstream first.
- `parser:297`, `RETURN 5.x` folds as native does: possibly a silent drop; a separate question.
- Vector capacity 2 048 pinned to native `DEFAULT_VECTOR_CAPACITY`: no measurement against it yet. A
  larger-batch experiment is a candidate change.
- Decode and page counters "identical across runs": hold only with one worker; to be scoped when a
  test needs it.
- Compaction in scan predicates (native-node-scan:612, native-csr-scan:395): measured wins (change
  135.2), kept.
- SIP heuristics, top-k cap, recursive cost constants, per-stage inspection sections and the stage 01
  spike smoke: defaults that block nothing today.

## D5. Code and tests

- `AND`/`OR` short-circuit in the row reference (`RowReferenceEvaluator:450,458`), the interpreted
  boolean kernels (a narrowed selection for the right operand only when it is fallible) and the
  emitter (the same rule in fused stages).
- The deferred-error protocol keeps one reported error per batch, defined by the row reference.
- Interpreted: `ShortCircuitEvaluator` (an `AND`/`OR` whose right operand may raise) narrows the row
  domain to the undecided rows with one reusable `INDEXED` selection, as `CaseExpressionEvaluator`
  does; an error-free right operand keeps the dense kernel.
- Fused: `StageIRBuilder` lowers such an `AND`/`OR` as `CASE WHEN NOT l THEN false ELSE l AND r END`
  (`OR`: `CASE WHEN l THEN true ELSE l OR r END`). The ELSE reads `l`'s nodes from the first WHEN,
  which runs over every row of the `CASE` (`StageIR.caseBranch` no longer counts first-WHEN nodes as
  members of later branches), so the emitter's guarded branches and deferred error slots give the
  row reference's error without new emitter code. A flat right operand that may raise would run
  once per batch, so it keeps the region scalar.
- `FilterPushDownOptimizer.reapply` orders only the conjuncts D2.3 leaves free; the error-free test moves
  from `PhysicalMapper.errorFree` to the planner, shared by the optimizer and the mapper.
- `PhysicalMapper.errorFree` becomes the D2.3 placement rule. Node scans take every error-free
  conjunct of the chain they can read, and a conjunct that may raise only when every conjunct
  applied before it is taken too; `ScanPredicates` keeps such a conjunct behind those candidates in
  its selectivity order. `ScanNodeTable` can own its predicates (filters not mapped, applied to
  every batch, `EXPLAIN` label `predicates`), but the mapper keeps the default of filters that stay
  and a sampling scan. An estimate-gated ownership was tried and dropped: owned scan predicates run
  on the interpreted evaluators inside the scan, so owning took the filters out of the fused stages
  (`CodegenModesTest`'s filter region vanished), against the aim of this change. Owning node-scan
  predicates should come back only together with generated scan-predicate stages and a measurement.
- Floating `MIN`/`MAX` in the total order: every offer path compares with `Float.compare`/
  `Double.compare` and stores canonical NaN bits. A null-free batch offers its extreme once, as
  change 135.14 does for integers: each value's canonical bits map to the signed key
  `bits ^ ((bits >> 63) >>> 1)`, whose order is the total order and which is its own inverse.
  JMH smoke (`FloatingMinMaxBenchmark`, laptop, 2.9 GHz, smoke preset, 3 iterations, one 2048-row
  batch into one entry, ns/op): extreme DOUBLE MIN 2474, MAX 1683, FLOAT MIN 1836, MAX 1991; per-row
  DOUBLE MIN 5086, MAX 5385, FLOAT MIN 6275, MAX 4479; 0.02-0.05 B/op on both paths. The errors are
  wider than the means on several cells; the direction (about 2-3x) matches change 135.14's integer
  result. A smoke result, not a gate; the AWS typed aggregate cells are not run here. Owning raising predicates in extends is
  implemented in change 135.16; this change only permits it.
- Rewritten tests:
  - `BooleanKernelsTest.orEvaluatesBothOperands`;
  - `ScalarKernelsTest` first error;
  - `CaseEvaluatorTest.anEarlierBranchWinsOverAnEarlierRow`;
  - `GeneratedRegionSemanticsTest` first-error cases;
  - `CaseStageTest.fusedCaseErrorsFollowTheScalarCaseOrder`;
  - `BooleanArithmeticCaseBindingTest` null `WHEN`, with the corpus entry `case-null-when-simple`
    set to `beyond-native`;
  - `AggregateFunctionTest` NaN;
  - `JoinOrderTest` key cap;
  - `ArchitectureMapTest` and `OwnershipMetadataTest` for the new class;
  - the engine-option tests.
- Golden tests that pin native internals (`NativeEstimateParityTest`, `BenchmarkNativePlanTest`,
  `RewritePassesTest`) stay as default-behaviour guards. They change only when a later change
  departs from a default.
