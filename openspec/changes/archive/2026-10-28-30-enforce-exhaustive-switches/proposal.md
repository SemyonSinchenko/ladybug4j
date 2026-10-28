# Proposal

Depends on: 29-add-contract-native-format-and-limits.

## Why

When a contract row changes (a type, codec or constant), the compiler should list
every place that must change. Java checks exhaustiveness only for switch expressions
and pattern switches without `default`. Old-style enum switch statements with
`default` silently absorb new constants.

## What Changes

- Every main-code `switch` over an enum (contract or not) or a sealed type has no
  `default`; a `switch` statement over an enum names every constant. The three
  audited `if`/`else` chains over `WalRecord` and `LogicalOperator` become pattern
  switches.
- Raw native codes that a contract table or a local enum closes are decoded once at
  the read boundary and then switched on as the enum.
- `default` stays only for open domains (primitive, `String`, or non-sealed class
  selectors). There it throws deterministically or returns a value that only means
  "unknown", such as raw-code rendering in inspector reports; it never acts as a
  closed-domain member, like the silent 1-byte copy in `JoinPayloads`/`RowBuffer`.
- A JDK-only architecture test (javac Tree API) checks the rule over every
  subproject's main sources, with no allowlist. Error Prone is not adopted: change 25
  showed it runs on JDK 25, but `MissingCasesInEnumSwitch` and
  `UnnecessaryDefaultInEnumSwitch` find none of the hiding `default` arms.
- Hot paths: only the per-row width switches in `JoinPayloads` and `RowBuffer`
  change, and only on the failure path.

## Non-goals

Other static-analysis rules; reformatting; test and generated sources; deleting
`WalRecord.Visitor` (change 25's REF-07).

## Capabilities

### New Capabilities
None.

### Modified Capabilities
- `common/contract-surface`: the exhaustiveness rule and its gate.

## Impact

Mechanical edits across modules and one architecture test in `main`; no new dependency.
