# docs/not-for-humans

Maintainer-approved committed documents that a test or a roadmap invariant needs but that
cannot be expressed as requirements with scenarios. Nothing else belongs here: no notes,
findings, measurements, or design history. A new file needs the maintainer's explicit
approval and an entry below in the same change.

| File | Purpose | Consumer | Why not a requirement | Approved |
|---|---|---|---|---|
| `architecture-map.md` | Maps every Gradle project and support-registry contract to its Ladybug `v0.22.1` counterpart and records intentional Java differences. | `ArchitectureMapTest`; requirement "Architecture map" in `openspec/specs/architecture/ladybug-contracts/spec.md`. | A per-contract table of several hundred rows; the requirement states the rule, this file holds the data. | 2026-10-30 |
| `kernel-decisions.md` (created by change 129) | One record per Vector API kernel or generated flavor: the measured win over a plain scalar loop under C2, and the crossover facts that select a flavor. | Roadmap invariant on Vector API kernels in `openspec/README.md`; requirements of change 129. | Measured results on a stated machine and JMH configuration, not checkable behavior. | 2026-10-30 |
