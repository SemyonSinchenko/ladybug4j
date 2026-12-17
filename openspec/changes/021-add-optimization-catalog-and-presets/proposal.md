# Proposal

Depends on: 016-add-optimizer-rule-spi-v2, 017-add-storage-provider-spi, 018-add-function-spi,
019-add-aggregate-and-table-function-spi, 020-add-extension-types-and-arrow-breadth, 006-add-scenario-workloads-beyond-joins.

Status: draft stub (maintainer direction 2026-12-13); scope to be designed.

## Why

Goal 3 of the 2026-12-13 direction: a "shop" where storage providers, optimizer rules, functions and
execution flags are plugins behind the public SPIs of 016, 017, 018, 019 and 020, the built-ins are the
first plugins (dog-fooding the SPIs; maintainer direction: decouple storage together with the rules), and
every rule or flag that pays back on some scenarios and not on others is an opt-in entry. Precedents already exist: the generated top-k stage became the opt-in
rule `GeneratedTopK` when it lost as a default (legacy 136), time-respecting ordered steps are an opt-in rule
(legacy 150.1), and the time-ordered adjacency switches itself on below a selectivity threshold (legacy 149).
What is missing is a catalog that says, for each entry, where it wins and where it loses, with evidence, and
a way for a user to pick a profile without reading the engine.

## What Changes

- One catalog of installed plugins (storage providers, rule sets, function libraries, types) and of opt-in
  rules and flags (codegen modes, vector capacity, region tiering, generated stages,
  temporal adjacency, ordered steps, beyond-native plan alternatives of 013-1..013-5, later plugin rules): name,
  what it changes, the scenarios of 006/005 where it wins and loses with the measured numbers and their scope,
  default on or off, and the risk.
- Named presets (for example `interactive`, `analytic`, `temporal`) that bundle entries, selectable by one
  database option and from Python.
- A rule that a default-on entry must not lose on the popular-benchmark parity line (007) beyond noise, and an
  opt-in entry must win on at least one catalogued scenario.
- `EXPLAIN` and the profile name the catalog entries that changed the plan or the execution.

## Non-goals

Automatic per-query choice from estimates (a later step once the catalog has evidence; the execution-time
choice from exact batch facts stays as it is).

## Capabilities

### New Capabilities
None (extends `optimizer/rules`).

### Modified Capabilities
- `optimizer/rules`, `codegen/fused-stages`, `main/client-session`, `python/embedding`.

## Impact

`optimizer`, `codegen`, `main`, `python`.
