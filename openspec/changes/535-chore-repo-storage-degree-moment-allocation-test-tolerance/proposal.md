# Proposal: Stabilize the degree-moment allocation-budget test

Status: draft stub, from change 492 (2027-01-02); not implemented; unplaced.

## Why

`NodeDegreeMomentsTest.aPassAllocatesNothingPerNode` (storage, tag `allocation`, run by
`slowCheck`) asserts that one degree-moment pass over 100,000 bound nodes allocates at most 128
bytes more than one over 3,000. On the maintainer's laptop (three containers sharing the host,
2027-01-02) it failed 4 of 6 runs on an unchanged storage module, for example 43,044 against 43,423
bytes (+379) and 42,851 against 43,403 (+552). Both sizes allocate about 43 KB per pass, which is per-pass
shells, not per-node objects: a per-node object would add megabytes over the 97,000 extra nodes.
The test's own comment says the pass's fixed shells vary by a few hundred bytes between runs, more
than its tolerance.

## What Changes (candidate)

1. Find what varies by a few hundred bytes per pass (scan-state or window-scratch shells sized by
   the node count's node groups, or JIT-dependent allocation) and either make it constant or measure
   it in the test.
2. Keep the assertion per node: compare against the shared `AllocationBudget` helper's tolerance per
   extra node rather than raising the fixed byte tolerance.

## Capabilities

### Modified Capabilities
- none (test stability)

## Impact

`storage` tests.
