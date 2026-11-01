# Proposal

Depends on: 47-add-ldbc-sf01-dataset-and-profiles.

## Why

Generated stages run by default (`CodegenOptions` mode `EAGER`). Their payoff has never
been shown end to end, and their templates in `CodegenTemplates` duplicate kernel logic
from `expression/`. Code generation is the project's research thesis (see
`openspec/README.md`). Its foundation is decided by measurement in change 104 and rebuilt
in change 105, where one kernel definition feeds both the interpreter and generated
stages. Until then, the existing templates must not grow, and the safe default is the
interpreter.

## What Changes

- **Smoke measurement:** one bounded run of the change 47 regression queries on SF0.1 in
  `INTERPRETED` and `EAGER` mode, using `profileQuery` (change 27):
  - single worker, pinned to one performance core where the machine is hybrid;
  - the share of execution time spent in expression-stage regions, from the JFR
    operator-morsel events, recorded per query;
  - the CODEGEN prepare phase in a fresh JVM (first compile, not a cache hit).

  The numbers and their exact scope are recorded in `design.md`. They are the Amdahl
  ceiling of filter/projection codegen on that workload, which is an input to change 104.
- **Default mode** becomes `INTERPRETED`. `EAGER`, `TIERED` and `VERIFY` stay selectable,
  and the existing generated-versus-scalar differential tests keep running.
- **Short coverage freeze:** until change 105 is archived, no change adds generated-stage
  templates or Vector API kernels. A generated region that meets an unsupported
  expression falls back as it does today, and diagnostics show the fallback.
- An architecture test pins the set of template-covered operations, so growing it is a
  visible spec delta. Change 105 replaces this pin with its own coverage rule.

## Non-goals

Deleting generated stages; tuning interpreted kernels; the execution-model decision
(change 104).

## Capabilities

### New Capabilities
None.

### Modified Capabilities
- `codegen/query-specific-simd`: the default mode (`Compilation modes`) and the coverage
  freeze.
- `python/embedding`: the default `codegen` of `Database` (`Database engine options`).

## Impact

`codegen`, `main` (options), the Python CLI default, tests that assumed `EAGER`.
Support-matrix: the `CodegenBackend` scope text states the default mode.
