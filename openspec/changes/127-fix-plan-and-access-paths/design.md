# Design

## Context

Change 124.15 design, "Session report"; the per-row fit and plans are in its scratch notes, the
committed evidence is this change's proposal and the provenance notes it adds.

## Decisions

### D1. Native first

No plan change without the native `v0.22.1` plan for the same query and the source lines that
produce it; a divergence from native needs a recorded reason.

### D2. One query, one fix, one golden

Each fix updates the plan golden of its query and adds a unit test over in-memory tables for the
rewrite; results stay equal to native's on the LDBC regression set at SF0.1 and SF1.

### D3. Gate (at most 60 minutes)

Accept per fix: its query's per-row cost at least halved at SF1, no LDBC query slower beyond the
noise rule.
