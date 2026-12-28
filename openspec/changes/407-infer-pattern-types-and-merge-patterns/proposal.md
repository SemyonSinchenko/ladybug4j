# Proposal: Infer pattern types and merge patterns

Status: draft stub from the maintainer's request of 2026-12-28 (the GOpt paper: Lyu, Zhou, Lai,
Yang, Lou, Zhou, Zhang, Zhou, "GOpt: A Generic Graph Optimizer", section 6.1 rule-based
optimization and section 6.2 type inference). Asked for change 402, which was already archived, so
it becomes its own change.

## Why

Ladybug4j binds unlabeled or multi-label pattern variables to every table that fits and then runs
native's label pruning by relationship connectivity, once, after binding, and not in `OPTIONAL
MATCH` (binder/query-binding spec, "After binding, label pruning ..."). GOpt infers types as a
fixpoint over the whole pattern against the graph schema (Algorithm 1): a queue of vertices ordered
by the number of candidate types; a vertex's types are narrowed by the types its neighbours'
schema edges allow, a changed vertex re-queues its neighbours, and an empty set makes the pattern
INVALID (an empty result before planning). Unknown so far: whether native's one pass already reaches
that fixpoint on every shape (long chains, cycles, several relationship tables per edge), and how
often the benchmark queries have narrower types than the binder keeps. Every table left in a
variable costs scans, label filters, `LABEL(...)` expressions, wider estimates (a node's domain
sums its tables) and more join-order candidates.

The same section lists heuristic rules over patterns joined by relational operators. These may
matter here:

- **FilterIntoPattern**: a selection after a pattern is pushed into the pattern's vertex or edge as a
  constraint. Ladybug4j already pushes predicates into scans and filters; check what is left (for
  example a `WITH ... WHERE` over carried nodes, or predicates on relationship properties).
- **JoinToPattern** (Fig. 4): two patterns joined on common vertices become one pattern, so join
  order sees one query graph instead of a fixed join between two plans. Ladybug4j plans each match
  clause's graphs separately and joins clauses on shared node IDs in clause order (planner
  logical-query "Correlated matches join on shared node IDs"); merging consecutive non-optional
  `MATCH` clauses, and the graphs of one clause that share a node, would let the cost model choose
  across them.
- **ComSubPattern** (common subpatterns of `UNION`/`JOIN` arms, matched once) is listed for
  completeness; measure whether any workload has it before building it.

## What Changes

- Audit label pruning against GOpt's fixpoint on a set of shapes and on the LDBC, LSQB, FinBench
  and SNB queries: count variables whose table set a fixpoint would narrow further. Native is the
  oracle for rows, not for the plan: narrowing must keep native's rows and `label()` names.
- If the audit finds narrowing: a fixpoint type inference after binding, including the empty-set
  case, with the `OPTIONAL MATCH` rule stated (an empty optional leg yields nulls, not an empty
  result).
- Measure what is left of FilterIntoPattern after the existing push-downs.
- Merge consecutive non-optional match clauses (and graphs of one clause) that share nodes into one
  query graph for join order, behind an opt-in rule first, with the plan and time measured on the
  benchmark queries; the planner's clause-by-clause correlation rules and native's plan pins are
  the risks.

## Capabilities

### Modified Capabilities
- `binder/query-binding`: type inference (label pruning) to a fixpoint, if adopted.
- `planner/logical-query`, `optimizer/rules`: pattern merging and filter-into-pattern rules.
- `optimizer/cost-model`: estimates over narrowed table sets.

## Impact

`binder`, `planner`, `optimizer`; plan goldens where narrowing or merging changes a plan.
