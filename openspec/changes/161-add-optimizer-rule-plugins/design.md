# Design

## Context

- `optimizer.OptimizerPass` is already one interface over every pass: `nativeName()`,
  `isNative()`, `status()`, `apply(root, PassContext)`. It is package-private in practice
  (`PassContext` is internal), and `PassSequence.nativeOrder()` is a fixed list built in code with
  checkpoints by position (`FLATTEN_FREE` before `FactorizationRewriter`, `FACTORIZED` after it).
- `PassSequence` already supports `replace`, `insertBefore` and `insertAfter` by pass name,
  keeping checkpoints at their positions; tests use them.
- Change 150.1 added the Ladybug4j step `TimeRespectingResultForm` and kept ordered steps as the
  execution switch `TimeRespectingSettings.orderedSteps` (off by default). The maintainer decision
  of 2026-12-02 asked to move such opt-in optimizations onto a rule system.
- The project guide permits an abstract extension system only on explicit request, which this
  change has. It also requires explicit control flow over service locators and classpath
  discovery, so registration stays explicit.

## Goals / Non-Goals

**Goals:**
- One public rule interface for built-in opt-in rules and user rules, dogfooded by ordered steps.
- Opt-in built-in rules switched on by name, per database.
- The checkpoints, the determinism and the plan cache stay sound for every configured sequence.

**Non-Goals:**
- Physical, execution or code-generation plugins. Rules rewrite logical plans only.
- Loading rules by class name or from the class path, including from Python.
- Stability guarantees for the plugin API beyond the project's 0.0.0.x rules.
- Moving the existing passes onto the interface (maintainer, 2026-12-02: ordered steps alone are
  enough to dogfood the API). `OptimizerPass` and `PassSequence.nativeOrder()` stay internal and
  unchanged; a later change may migrate the passes.
- Disabling passes of the default sequence.

## Decisions

### D1. The interface

```java
public interface OptimizerRule {
  String name();                     // unique; never the name of a pass of the default sequence
  Placement placement();             // BEFORE or AFTER an anchor: a pass name of the default sequence
  LogicalOperator apply(LogicalOperator root, RuleContext context);
  default String version() { return ""; }   // part of the plan cache identity
}
```

- `RuleContext` is a new public read-only view: the statistics snapshot, the bound statement and
  `reason(String)`. The internal `PassContext` implements it and keeps its non-public parts (the
  planning estimator, attached estimates).
- A configured rule enters the sequence through a small internal adapter, `RulePass implements
  OptimizerPass`, inserted with the existing `insertBefore`/`insertAfter`, so the checkpoints keep
  their positions. Built-in opt-in rules live in a registry keyed by name; the only entry is
  `TimeRespectingOrderedSteps`.
- Alternative: an annotation-driven registry. Rejected, because the project guide rules out
  annotations with hidden behaviour.

### D2. Anchors

- Every pass name of the default sequence is an anchor. A rule placed after an anchor that
  carries a checkpoint runs before that checkpoint, as `PassSequence.insertAfter` does today.
- Rules at the same anchor run in registration order; opt-in built-ins register before user rules.

### D3. Configuration and cache identity

- `DatabaseOptions.optimizerRules(OptimizerRules)` holds the enabled opt-in names and the user
  rule objects in registration order.
- The open validates names, anchors and duplicates before any query runs.
- The plan cache key adds `rulesIdentity`: the ordered list of rule names, with each user rule's
  `version()` string (a default method returning `""`), hashed once at open.

### D4. Failure isolation

`Optimizer.optimize` already wraps a pass failure in a planner invariant error naming the pass. The
same wrapping covers every rule, with any unchecked exception kept as the cause. A user rule cannot
leak partial state, because it sees immutable plans only.

### D5. Ordered steps as an opt-in rule

- The new rule `TimeRespectingOrderedSteps` (opt-in, after `TimeRespectingResultForm`) sets an
  `orderedSteps` mark on the applied `TimeRespectingCondition`.
- The physical mapper passes the adjacency store only to marked extends.
- `TimeRespectingSettings.orderedSteps` and its engine option are removed; the benchmark kit gains
  the engine option `optimizer.rules=<name,...>`.
- `EXPLAIN` shows `orderedSteps` only on marked extends, so it reports the decision rather than
  eligibility.

### D6. Python

`Database(path, optimizer_rules=[...])` passes opt-in names to the bridge as a list of strings. The
error lists the opt-in rules the jar reports. People-facing text names rules and says "off by
default"; it does not explain the anchors.

## Risks / Trade-offs

- [A large public surface: user rules rewrite `LogicalOperator` records] → the Javadoc says the
  plan API is unstable; an architecture test keeps `RuleContext` free of storage and execution
  types.
- [A user rule makes wrong plans that pass the checkpoints] → disclosed in the trace as a user rule;
  the result guarantee binds built-ins only.
- [The plan cache serves a plan of another configuration] → the rule-set identity in the key, with
  a test.

## Open Questions

- Should the Python TUI show the enabled opt-in rules in its status line?
