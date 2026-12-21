# Proposal

Draft stub from change 057 (2026-12-20); the maintainer places it in the order table.

Depends on: 057-strength-reduce-constant-operands-and-vector-arithmetic (design D4).

## Why

After 037's generated node-scan predicates, scenario `node-double` (`a.score * a.score + a.p6 / 3000.0 > 0.75`) spends
its remaining time in the per-row arithmetic kernels (037 profile: AWS host C, c7i, scenario-medium, eager, 1 worker,
async-profiler, one session). 009 named vector flavors of the nullable `INT64` and `DOUBLE` `+` as the first
candidates; legacy 135.22 measured a Vector API nullable `INT64` `+` at 0.44 of the interpreter loop (JMH, laptop,
provisional). 057 built only the constant-divisor flavor.

## What Changes

- An upper bound first: JMH of the dense interpreter loop against a Vector API loop for nullable `INT64` and `DOUBLE`
  `+`, `-`, `*`, over `ALL` and `BITMASK` selections and null shares, on the gate machine.
- If it pays: hand-written `codegen.runtime` vector kernels called as a per-batch flavor, with their kernel decision
  record, as the compare-to-bitmask flavor is.
- Gate: scenario `node-double`, `edge-aml-math` and the typed arithmetic queries against the 057 tree, noise cell,
  four forks.

## Impact

`codegen` runtime kernels, `expression` kernel loops, `docs/not-for-humans/kernel-decisions.md`.
