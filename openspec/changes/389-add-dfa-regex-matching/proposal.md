# Proposal: DFA regular-expression matching

Status: draft stub from the benchmark analysis of 2026-12-27; scope to be designed.

## Why

`=~` runs on the vendored re2j, whose only matcher is the NFA simulation (`Machine`); native uses
RE2 with its lazy DFA. Custom query s1 (`m.content =~ '.*[0-9]{4}.*'`) takes
256 ms on SNB SF1 against 52.5 ms for native, and s2 (`(?i).*(war|battle|army|empire).*`) 489 ms
against 55.0 ms (run `aws-all-main`, m7a.4xlarge, warm). On a local JFR sample of s1 (SF0.1)
`Machine.add`, `Machine.step`, `Machine.match` and `Machine$Queue.contains` take 66% of all
samples. s3 (`STARTS WITH`, `CONTAINS`, `ENDS WITH`) is 1.43 s against 375 ms for native and is
dominated by the joins and `count(DISTINCT)`, not by the string predicates.

## What Changes

- Add a lazy DFA (state cache bounded per pattern and per worker) to the vendored re2j for
  full-match `=~`, with the NFA as the fallback when the cache overflows, and keep re2j's semantics.
- Strip leading and trailing `.*` from full-match patterns into an unanchored search, and use a
  required-literal prefilter (`war|battle|...`) where the pattern has one.
- A differential test against the NFA over a pattern corpus, and a focused JMH case.

## Capabilities

### Modified Capabilities
- `function/strings`

## Impact

`re2j`, `function`.
