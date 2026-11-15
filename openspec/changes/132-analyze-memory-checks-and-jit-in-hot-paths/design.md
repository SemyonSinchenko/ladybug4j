# Design

## Context

Profiles: `.agents-memory/124-15/prof` (scratch; the committed record is this design). JIT facts:
the change 124.11 per-fork facts in every runner result. Rules: AGENTS "Loop shape the JIT can
optimize" and the memory and ownership contract (bounded segments only).

## Decisions

### D1. Measure the compiled code, not the source

Each suspect loop gets a focused JMH case reproducing the profile's access pattern, run with
`perfasm` (or `-XX:+PrintAssembly` through hsdis) and `PrintInlining`; the finding is what the
assembly shows inside the loop.

### D2. One fix at a time, each with a before/after record

A fix lands only with its JMH before/after (time and allocation per operation) and a
re-profile of the LDBC query that showed it; a fix that does not move the query is reverted.

### D3. JIT behaviour report

Per LDBC query at SF0.1: C2 queue and activity over warm-up and measurement, deoptimizations by
reason, tier of the top methods at the end; a query whose hot methods are not at tier 4 by the
measured window is a finding.

### D4. Gate (at most 60 minutes)

LDBC SF0.1 and SF1 at 1 and 4 workers and the typed `small` core filters, HEAD against the 131
tree, two forks per one-worker cell; accept the change with any fix that moves its queries, and
record the analysis either way.
