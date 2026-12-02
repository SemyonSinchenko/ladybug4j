# Proposal

Depends on: 150-1-time-respecting-dominance-and-step-kernel (archived first), the archived
optimizer baseline (stage 20 and its follow-ups).
Status: accepted by the maintainer on 2026-12-02, placed right after change 150.1. Scope narrowed
the same day: ordered steps are the only built-in rule, which is enough to dogfood the API; the
existing passes stay as they are.

## Why

Change 150.1 kept the time-respecting ordered steps (mechanism D) as an opt-in: it wins 2–10 % on
dense and hub-heavy graphs and costs about 3 % on sparse ones. Today the opt-in is an internal
execution switch, so an optimization that pays only for some data has no proper place to live.
The maintainer wants:
- opt-in rules, off by default, that a user enables by name for their data (for example ordered
  steps on power-law graphs);
- a public interface, so a user can add their own rule;
- later, most built-in rules on the same system. This change dogfoods the API with one built-in
  rule; moving the existing passes onto it is left to a later change.

The optimizer already has the shape: `OptimizerPass` is one interface over every pass, and
`PassSequence` places passes at named positions with validation checkpoints. What is missing is a
public contract, a way to configure the sequence per database, and the rules that a plugin may
not break.

## What Changes

- **Public rule interface** (`OptimizerRule`): a name, a placement relative to named anchors of the
  sequence, a default state (on or opt-in), and a pure rewrite of the logical plan with a read-only
  context (statistics, the reason trace). A rule sees no storage, memory or execution state.
- **Anchors:** a rule runs before or after a named pass of the default sequence. The existing passes
  stay internal and unchanged, and native order stays the default sequence.
- **Configuration per database:** `DatabaseOptions` enables opt-in built-in rules by name and
  registers user rule objects explicitly. There is no classpath scanning and no `ServiceLoader`.
- **Ordered steps become an opt-in rule** (`TimeRespectingOrderedSteps`). It marks the extend in
  the plan, and the execution switch `TimeRespectingSettings.orderedSteps` is removed.
- **Safety:** every configured sequence still runs the validation checkpoints at their positions.
  A failing or throwing rule fails the query with a planner error naming the rule. No cached plan
  is shared between databases with different rule sets. The trace lists every rule, built-in or user, with its
  origin.
- **Python:** `Database(..., optimizer_rules=[...])` enables opt-in built-in rules by name. User rules
  are Java objects, so they are registered only through the Java API.

## Capabilities

### New Capabilities

- `optimizer/rule-plugins`: the public rule interface, placement by anchors, opt-in and user
  rules, per-database configuration, failure isolation, determinism and cache keys, and
  disclosure.

### Modified Capabilities

- `optimizer/graph-aware`: "Native pass order" governs the default sequence; a configured sequence
  may add opt-in and user rules at its anchors under `optimizer/rule-plugins`.
- `graph/time-respecting-expansion`: "Ordered steps" are switched on by the opt-in rule, not by an
  execution option.
- `python/embedding`: "Database engine options" gains `optimizer_rules`.

## Impact

- Code: `optimizer` (rule interface, registry, `PassSequence` with configured rules), `main`
  (`DatabaseOptions`, the rule-set identity), `processor` (the ordered-steps mark replaces the execution
  switch), `python` (the option and its validation), `benchmark` (the engine option
  `graph.timeRespecting.orderedSteps` becomes `optimizer.rules`).
- Public API: `OptimizerRule`, its context and placement types, and the `LogicalOperator` records
  they rewrite. The project is at 0.0.0.x, so the plugin API is unstable like every other API, and
  its Javadoc says so.
- `support-matrix.json`: a new `optimizer` entry `OptimizerRule` (IMPLEMENTED). The `PassSequence`
  scope text gains configured sequences. The `TimeRespectingSearch` scope text names the rule
  instead of the switch.
- Native compatibility: none. The default sequence and its plans are unchanged.
