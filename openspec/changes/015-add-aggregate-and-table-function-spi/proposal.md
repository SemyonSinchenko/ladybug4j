# Proposal

Depends on: 014-add-function-spi.

Status: draft stub from the 2026-12-11 reset; scope to be designed.

## Why

The function SPI of 014 covers scalar functions. Aggregates and table functions stay closed:

- `processor/hash-aggregate` "Implemented aggregate functions" is a type-by-function inventory.
  Since change 136, aggregate steps are `AggregateDefinitions` with a caller-side overflow test,
  which is close to an SPI shape already.
- Aggregate state lives in off-heap fixed-width slots and spills as Arrow IPC (changes 137-138).
  Object serializers for operator state are banned (Kryo was argued against and the maintainer
  accepted; AGENTS.md), so plugin state must be fixed-width or Arrow-shaped too.
- Table functions are 13 native catalog functions computed at bind time from the v49 catalog, with
  parameters refused (change 157, `binder/query-binding` "In-query CALL binding"). Change 157 left
  `show_functions`, `current_setting`, storage-diagnostic functions and parameters as arguments open.
- `id()` binds as a rewrite through the REWRITE function family (change 118); a REWRITE kind in the
  SPI lets plugins add such functions without new binder code.

## What Changes

- An aggregate SPI: fixed-width state, init, update, merge and finalize as definitions, the overflow
  and null rules of 136, multiplicity handling, spill through the existing state layout.
- A table-function SPI producing Arrow batches, usable as a plan source, with parameters.
- Built-in aggregates and the catalog table functions register through these SPIs; catalog
  functions read through the storage-provider catalog (013).
- A REWRITE function kind for bind-time rewrites; the native rewrite functions still rejected after
  118 (`START_NODE`, `END_NODE`, `ROWID` and others) register through it.

## Non-goals

- New aggregates or numeric semantics (023); window functions.

## Capabilities

### Modified Capabilities
- `function/registry`: aggregate, table and rewrite kinds.
- `processor/hash-aggregate`: aggregates come from registered definitions.
- `processor/relational-operators`: table-function source.
- `binder/query-binding`, `planner/logical-query`: binding and planning of registered table functions.
- `codegen/kernel-emitter`: aggregate steps as registered definitions.

## Impact

`function`, `processor`, `binder`, `planner`, `codegen`, `main`.
