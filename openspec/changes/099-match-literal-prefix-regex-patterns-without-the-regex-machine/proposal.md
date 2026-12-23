# Proposal

Draft stub from change 078 (2026-12-22); the maintainer places it in the order table.

Depends on: 078-bound-string-structural-and-partial-fusion-on-a-workload (design D2).

## Why

On scenario-medium `fuse-partial-regex` (`WHERE a.name =~ 'a.*' AND (a.p1 * 3 + a.p2) % 7 = 0`, 2M accounts)
Ladybug4j takes 293 ms (eager) and 295 ms (interpreted) against native's 103 ms. Scope: AWS c7i host B, C1E/C6 off,
warm, 1 worker, 2 rounds, one session. The regex machine (`RegexFunctions.fullMatch`, `Utf8Matcher.find`,
`Machine.match` and `Machine.step`) takes about 60 % of the CPU samples. The pattern is a literal prefix followed by
`.*`. Its full match is a byte prefix test, plus a check that the rest of the string has no line terminator (`.`
does not match one).

## What Changes

- Candidate: at bind or kernel setup, recognise full-match patterns that are a literal (no metacharacters) or a
  literal followed by `.*` and evaluate them with byte comparisons and a line-terminator scan, with the same
  results as the regex machine for every input, including invalid UTF-8 and line terminators.
- Measure against the regex machine and native on the scenario query and any workload regex.

## Impact

function (regex kernels), expression (kernel setup).
