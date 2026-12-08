# docs/not-for-humans

Maintainer-approved committed documents that a test or a roadmap invariant needs but that
cannot be expressed as requirements with scenarios. Nothing else belongs here: no notes,
findings, measurements, or design history. A new file needs the maintainer's explicit
approval and an entry below in the same change.

| File | Purpose | Consumer | Why not a requirement | Approved |
|---|---|---|---|---|
| `architecture-map.md` | Maps every Gradle project and support-registry contract to its Ladybug `v0.22.1` counterpart and records intentional Java differences. | `ArchitectureMapTest`; requirement "Architecture map" in `openspec/specs/architecture/ladybug-contracts/spec.md`. | A per-contract table of several hundred rows; the requirement states the rule, this file holds the data. | 2026-10-30 |
| `kernel-decisions.md` (created by change 124.9) | One record per Vector API kernel or generated flavor: the measured win over a plain scalar loop under C2, and the crossover facts that select a flavor. Also the policy for losing mechanisms kept behind built-in opt-in optimizer rules, with their records. | Roadmap invariant on Vector API kernels in `openspec/README.md`; the kernel check of the fourth performance checkpoint (change 135). | Measured results on a stated machine and JMH configuration, not checkable behavior. | 2026-10-30 |
| `benchmark-2026-11-checkpoint.md` | Report of the change 124.1 night benchmark and its follow-up analyses (coverage, defects, gaps, attribution, memory-model and loop-shape research), with exact scope and stability labels. | Changes 124.2–124.9 (their proposals cite it) and the maintainer's plan review. | Measurements and attribution on a stated machine and session, not checkable behavior; raw data is git-ignored. Approved as an explicit exception to "no findings or measurements" by the maintainer. | 2026-11-12 |
