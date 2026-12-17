# Proposal

Draft stub from change 013-4 (2026-12-17); the maintainer places it in the order table.

Depends on: 013-4-form-stages-and-probe-shapes (candidates C7, C24, C25, C41, C45, C48, not measured there).

## Why

013-4 took conjunct order (C31) and bounded hub parallelism (draft 051), relation predicates (draft 052) and probe
misses (draft 053). The stage-formation candidates need work in the code generator that did not fit it, and none
has an upper bound yet. Their evidence, kept from the 013-4 proposal (005 session, AWS c7i.4xlarge, C1E/C6 off,
smoke, one fork, indicative only): expression regions are a median of about 3 % of interpreted LDBC SF0.1 time;
adaptive is equal or worse where work sits outside regions (LSQB 1.62 against 1.55 interpreted at 4 workers) and
2.6-4.2x faster where a deep expression sits inside one (`edge-case-sum` 2.76 -> 0.65, `node-case` 1.26 -> 0.49,
temporal a10 0.61 -> 0.20). 013-4 profiles (host A, scenario-medium, interpreted default mode) found
`edge-case-sum` spending its time in the interpreted `CASE` and `node-double`/`node-bool` decode-bound.

## What Changes

Each candidate as a switchable alternative with its upper bound first, then its implementation if the bound pays:

1. C45: stage membership by cost, partial fusion around an unsupported node, one stage for cheap owned extend
   conjuncts, common subexpressions across filter and projection, and the loop shape inside a region.
2. C7: fusion through the hash-join probe for cache-resident build sides.
3. C24/C25: fused structural kernels and string outputs; zero-copy struct field extraction.
4. C41: one fused scan-decode-filter-aggregate stage for single-pipeline scans.
5. C48: literals as dynamic constants the JIT can fold, against the stage-cache reuse it costs.
