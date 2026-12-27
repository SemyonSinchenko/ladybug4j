# Proposal: One DATE upper bound

Status: draft stub from change 373 (2026-12-27); scope to be designed.

## Why

Change 320 split "a `DATE` upper bound beyond native's two bounds" (legacy 144, 145) into change
373, which left it out: the item does not say which bound is wanted. Native v0.22.1 has two
different limits. Parsing date text rejects years above 294247, and a month step past that year
fails with `Date out of range: 294248-1-31`. A day step past it crashes native. A `DATE` value is
an `INT32` day count, which reaches about year 5,881,580, and Ladybug4j's own arithmetic fails at
different points depending on the operation (`Temporal results stay in range` in
`function/temporal`).

## What Changes

- Recommended: one bound for every `DATE` producer (text parsing, day and month steps, `make_date`,
  `add_months`, casts from timestamps) and for date text, chosen as either the `INT32` day range or
  the timestamp range (year 294247), with a range error past it. The maintainer picks the bound.
- Record native's two bounds and the day-step crash in
  `fixtures/native-v49/provenance/upstream-defects.md` if the chosen bound diverges.

## Capabilities

### Modified Capabilities
- `function/temporal`

## Impact

`common` (`TemporalMath`, date text), `function`, `binder`.
