# Proposal: Describe provider access costs to the optimizer

Status: draft stub, from the maintainer's research request on a Neo4j Community analytical plugin (2026-12-30): a separate GPLv3 project that keeps Neo4j's topology as an in-memory CSR inside the Neo4j JVM and reads properties lazily from Neo4j's store through a ladybug4j storage provider. No Neo4j code reaches this repository; every change below is generic and must be used by a built-in. Not implemented; unplaced.

Depends on: 338-add-optimizer-cost-profile-and-expression-rules, 330-add-arrow-in-memory-provider
(capability descriptor), 461, 462.

## Why

A plugin cannot teach the planner how its storage behaves today:

- `OptimizerRule` only rewrites; `RuleContext` deliberately offers nothing from storage.
- `LogicalOperator` is sealed, so a plugin cannot add operators (and should not: operators stay
  in core).
- The cost model and its constants are the native ones (338 makes them a profile).

A row-store provider needs the optimizer to know that a full column scan reads every entity's
property chain, that zone maps do not exist, and what a fetch by ID costs.

## What Changes (candidate)

1. A provider access description on the storage handle, per table and column: column-scan cost
   per row, fetch-by-ID cost per row and per property, zone maps yes/no, index kinds (with 465 or
   a later change for text `CONTAINS`/`ENDS WITH`, point distance, full-text).
2. The cost profile of 338 reads it in join order, SIP and the placement rule of 462.
3. The native provider supplies its own description (measured constants with their scope), so the
   SPI has an in-tree user.

## Scope

`storage` (SPI), `optimizer` (cost profile), `planner`.
