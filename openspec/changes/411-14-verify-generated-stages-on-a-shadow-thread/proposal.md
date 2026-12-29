# Proposal: Warm and verify generated stages on a shadow thread

Status: draft stub. Codegen block, from change 411-6 (2026-12-29), which built the foreground form
of warm-up only. Open until a gate shows the foreground form's cost on short queries, or until
generated-stage verification in production is wanted.

## Why

411-6 warms a newly compiled region class at interpreted morsel boundaries, on the worker, within a
quarter of the key's interpreted time. Its proposal's first form was a background shadow thread on
the compile service that takes sampled real batches, runs them through the generated path, and
compares the output with the foreground's (a free check of generated code; a mismatch disables the
stage for the key and is reported). That form was not built: it needs input leases retained across
threads for each sampled batch, and the foreground form needs none.

## What Changes

- A shadow thread on the compile service, taking a sampled batch only when idle and dropping batches
  when behind; it retains the sampled batch's leases before taking it and releases them when done.
- Output comparison against the foreground result; a mismatch disables the key's stage and is
  reported in the profile.
- Mechanism tests: a shadow that falls behind holds no lease; a mismatch disables the stage; buffers
  are released once on success, failure and cancellation.

## Gate

AWS, the maintainer's runs, against the 411-6 foreground form: SF0.1 and SF1 LDBC/LSQB, temporal,
types, at 1 and 8 workers, warm and cold, noise cell, at least four forks; first-N execution time
shorter beyond noise and no cell above 1.05.

## Capabilities

codegen/fused-stages (modified: "Warm-up of a published stage").
