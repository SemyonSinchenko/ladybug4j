# Proposal

Status: draft stub from change 019 (2026-12-25), which shipped the table-function SPI as code shape
only: `binder.spi.TableFunction` computes its whole table at binding from constant arguments.

Depends on: 019-add-aggregate-and-table-function-spi.

## Why

A bind-time table cannot read data, take parameter arguments, or produce more rows than fit in a
bound statement. Native's scan functions and the catalog functions change 157 left open
(`show_functions`, `current_setting`, storage diagnostics) need a table function that runs.

## What Changes

- A table function evaluated at run time as a plan source producing Arrow-layout batches under the
  memory manager, with parameters as arguments and cancellation.
- The bind-time form kept for catalog functions, or folded into the run-time form, decided by a
  measured comparison of plan and bind cost.
- The open native catalog functions as built-in implementations.

## Capabilities

### Modified Capabilities
- `binder/query-binding`, `planner/logical-query`, `processor/relational-operators`.

## Impact

`binder`, `planner`, `processor`, `main`.
