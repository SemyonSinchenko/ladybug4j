# Proposal: Verify generated stages on sampled batches

Status: draft stub, from change 411-14 (2027-01-01), which closed the shadow thread's warm-up role on its
bound and kept the verification role open. Not implemented; not measured.

## Why

Generated code is never checked against the interpreter in production. A shadow run of sampled real
batches, compared with the foreground result, would be a free differential check. 411-6 did not build it,
because it needs input leases retained across threads, and the foreground warm-up needs none.

411-14 dropped the shadow thread as a warm-up mechanism: foreground warm-up is about 3 % of the cold
20-run time of the compute workload (AWS c7i host C, 1 worker, cold forks, session of 2026-12-31), and
411-14 bounded it further. The verification role has no measurement against it.

## What Changes (candidate)

- A background thread on the compile service takes a sampled batch only when idle, and drops batches when it
  falls behind. It retains the batch's leases before taking it and releases them when done. It evaluates
  the batch on the stage's other path and compares the results. On a mismatch it disables the stage for its
  key and reports the mismatch in the profile.
- Opt-in first (a test and soak option). It becomes a default only if its cost is measured as zero at the
  warm geomean.

Mechanism tests: a shadow that falls behind holds no lease; a mismatch disables the stage; buffers are
released once on success, failure and cancellation.

## Capabilities

### Modified Capabilities
- `codegen/fused-stages`
- `processor/pipeline-runtime` (shadow batches and their leases)

## Impact

`codegen` (compile service), `processor` (`HandOffTap`, lease retention).
