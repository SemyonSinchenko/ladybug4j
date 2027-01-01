# Tasks: Stress the planner with equivalent phrasings and synthetic shapes

1. Catalog: the rewrites of design D2 as a parse-tree generator in `benchmark`, each with its
   precondition check and a unit test showing equal rows over an in-memory graph.
2. Hand-written variant files for the D2 list, next to the LDBC, LSQB, shape and temporal
   originals, with their equivalence argument in the workload manifest.
3. Plan fingerprint and the plan-stability test (design D3) with `phrasing-allowlist.json`,
   seeded with the differences left after changes 496-499, 503 and 504 (draft 508); fold the
   single-rewrite planning tests of those changes into it where the catalog covers them.
4. The phrasing matrix workload and report (design D4); a local smoke of three groups.
5. The synthetic shape workload (design D6): generator with a pinned seed, the ratio groups, the
   cross-phrasing answer check, and a local smoke of the generator at a small size.
6. Spec delta: `benchmark/workloads` (the phrasing and shape workloads and their gates) and a testing
   requirement that the corpus's equivalent phrasings plan alike up to the allowlist.
7. A maintainer-run AWS session of both workloads; record the ratios in `measurements.md` and file
   a draft for every new difference.
