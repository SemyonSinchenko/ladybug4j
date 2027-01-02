# Tasks

- [x] Reproduce the fault on reconstructed cycle shapes (SNB SF0.1): c3 with the credit on, off
- [x] Credit masked intersection builds in `NativeCostModel` (`intersectBuildCredit`)
- [x] Hand-checked unit test of the intersection credit; the rule's tag-cycle plan becomes the
      intersection (`MaskedClosingBuildsTest`)
- [x] Plan diff new against old on LSQB SF1, the LDBC-style and SNB shape queries: no change
- [x] Spec delta: optimizer/rules "Masked closing builds rule"
- [x] Hand part A item 3, part B and part C to draft 552
- [ ] Maintainer gate: benchmark-project custom/cycles c1-c4 (SF0.1, SF1), bi17, bi18, corpus
      digests, with the rule on and off
- [ ] Archive: history row and decision, sync the spec delta, delete this directory
