# Tasks

- [ ] 0.1 Maintainer discussion (change 135.25 design D4): adopt, narrow or drop this change.
- [ ] 1.1 ClassFile emitter for the stage IR covered by the change 135.22 prototype; definition-method calls; hidden-class definition and cache key unchanged.
- [ ] 1.2 Close the coverage gaps: 128-bit, flat, `CASE` regions (and vector-flavor regions once change 151.3 lands); coverage test against today's descriptor set.
- [ ] 1.3 Differential, first-error, bytecode-budget and allocation-budget tests on the new backend.
- [ ] 2.1 Remove Janino (dependency, pin, access and smoke scenarios, `spike` and `function` uses); spec deltas.
- [ ] 3.1 AWS gate against the Janino backend in one session; record numbers and the outcome in design.md.
- [ ] 4.1 `checkFormat`, `check`, `git diff --check`; regenerate `support-matrix.json` and `build-manifest.json`; archive.
