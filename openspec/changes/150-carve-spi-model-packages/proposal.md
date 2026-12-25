# Proposal

Status: draft stub from change 016 (2026-12-25). The maintainer accepted exporting the existing
model packages as unstable SPI model (option 1) and asked for this narrowing as a later step
(option 2).

## Why

Change 016 exports whole packages so that optimizer rules can see the logical plan: `optimizer`,
`planner`, `binder`, `catalog`, `common.types` and `common.contract`. Those packages also hold the
planner, the binder, the optimizer entry point and many helpers, so the public surface is much
wider than the model. `LogicalOperator` (28 nested records) depends on about 20 planner helper
types (`OperatorSchemas`, `PlanValidator`, `PlanBuilder`, `SipInfo`, ...), on binder expressions
and on catalog entries; 139 files import it. Later SPIs (200 sinks, 017 storage providers, 018
functions) add `common.vector` and `common.memory` types to the same question.

## What Changes

- Move the model types into dedicated packages (for example `planner.plan`, `binder.expression`,
  `catalog.entry`) and export only those; implementation packages go back to qualified exports.
- Untangle the plan records from schema computation and validation where that blocks the move.
- `ModuleExportsTest` pins the narrower set.

## Non-goals

- Narrow per-SPI views that built-ins could not use (option 3, rejected 2026-12-25).
