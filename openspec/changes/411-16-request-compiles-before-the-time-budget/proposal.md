# Proposal: Request compiles before the adaptive time budget is spent

Status: draft stub. Codegen block, from change 411-6 (item 4 of its proposal, not built), 2026-12-29.

## Why

The adaptive trigger compiles a stage key once its interpreted time reaches 200 ms (per key since
411-5). The budget was tuned in one session at SF1 (500 ms slightly better on LDBC, 50 ms worse).
With warm-up bounded per key (411-6), an earlier request may cost little: emit and define take
0.2-0.8 ms, C2 a median 7-13 ms (411-1).

## What Changes

Candidate triggers, each measured against 200 ms: the first morsel boundary when the source's planned
morsel count exceeds a threshold; a lower budget; the stage-cache hit, as today. A request whose
executions all ended is cancelled unless another execution waits for the same key.

## Gate

AWS, the maintainer's runs: SF0.1 and SF1, 1 and 8 workers, warm and cold, noise cell, at least four
forks; time until the generated path runs shorter, no cell above 1.05 against the 200 ms budget.

## Capabilities

codegen/fused-stages (modified: "Adaptive compile trigger by measured time").
