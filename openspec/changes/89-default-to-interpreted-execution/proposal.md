# Proposal

Depends on: 47-add-ldbc-sf01-dataset-and-profiles.

## Why

Generated stages run by default (`CodegenOptions` mode `EAGER`). Their payoff has never
been shown end to end, and their templates duplicate kernel logic from `expression/`. The
next phases add many types, operators and functions. If generated coverage grew with
them, every function would be written twice before anyone knew whether generation wins.
Kernel and generated-stage work is planned as one optimization phase after breadth
(changes 52, 57–59, 80, 81).

## What Changes

- **Smoke measurement:** one bounded run of the change 47 regression queries on SF0.1
  in `INTERPRETED` and `EAGER` mode, using `profileQuery` (change 27). The numbers and
  their exact scope are recorded in `design.md`.
- **Default mode** becomes `INTERPRETED`. `EAGER` and the other modes stay selectable,
  and the existing generated-versus-scalar differential tests keep running.
- **Coverage freeze:** until change 52, no change adds generated-stage templates or
  Vector API kernels. New expressions, types and operators are scalar only. A generated
  region that meets an unsupported expression falls back as it does today, and
  diagnostics show the fallback.
- An architecture test pins the set of template-covered operations, so growing it is a
  visible spec delta.

## Non-goals

Deleting generated stages (change 52 decides per kernel); tuning interpreted kernels.

## Capabilities

### New Capabilities
None.

### Modified Capabilities
- `codegen/query-specific-simd`: the default mode and the coverage freeze.

## Impact

`codegen`, `main` (options), the Python CLI default, tests that assumed `EAGER`.
Support-matrix: the `CodegenBackend` scope text states the default mode.
