# Proposal

Depends on: 29-add-contract-native-format-and-limits.

## Why

When a contract row changes (a type, codec or constant), the compiler should list
every place that must change. Java checks exhaustiveness only for switch expressions
and pattern switches without `default`. Old-style enum switch statements with
`default` silently absorb new constants.

## What Changes

- Every behavioral `switch` over a contract enum or a sealed type becomes a switch
  expression or pattern switch with no `default`.
- `default` stays only for open domains, such as raw native codes read from bytes,
  and must fail deterministically. The change 25 classification lists every
  remaining site.
- If change 25 confirms Error Prone works on JDK 25, enable it as a build-only
  dependency with only `MissingCasesInEnumSwitch` and
  `UnnecessaryDefaultInEnumSwitch` as errors. Otherwise add a local architecture
  test with the same intent.
- Hot paths are unaffected: per-value switches are already banned there.

## Non-goals

Other static-analysis rules; reformatting.

## Capabilities

### New Capabilities
None.

### Modified Capabilities
- `common/contract-surface`: the exhaustiveness rule and its gate.

## Impact

Mechanical edits across modules and one build-only dependency or architecture test.
