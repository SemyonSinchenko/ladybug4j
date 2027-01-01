# Tasks: Stress the planner with equivalent phrasings

1. Catalog: the rewrites of design D2 as a parse-tree generator in `benchmark`, each with its
   precondition check and a unit test showing equal rows over an in-memory graph.
2. Hand-written variant files for the D2 list, next to the LDBC, LSQB, shape and temporal
   originals, with their equivalence argument in the workload manifest.
3. Plan fingerprint and the plan-stability test (design D3) with `phrasing-allowlist.json`,
   seeded with the differences of drafts 496-499.
4. The phrasing matrix workload and report (design D4); a local smoke of three groups.
5. Spec delta: `benchmark/workloads` (the phrasing workload and its gate) and a testing
   requirement that the corpus's equivalent phrasings plan alike up to the allowlist.
6. A maintainer-run AWS session of the workload; record the ratios in `measurements.md` and file
   a draft for every new difference.
