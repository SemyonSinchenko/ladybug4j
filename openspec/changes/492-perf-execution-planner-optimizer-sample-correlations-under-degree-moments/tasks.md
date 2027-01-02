# Tasks

- [x] Gate moments with closure samples, and with `NegatedEdgeDensity` as well, against the old
      default with a noise cell on LSQB, LDBC regression, the shapes and benchmark-project SNB at
      SF1, 4 rounds, 1 and 8 workers (AWS).
- [x] Gate `EmptyListCosts` on top of the three rules against the same default.
- [x] Attribute bi16's loss; record it as a draft.
- [x] Measure the cold cost of the statistics passes.
- [x] Turn `DegreeMomentEstimates`, `ClosureSampleEstimates` and `NegatedEdgeDensity` on by default;
      update the contract entries, the Python docstring, the architecture map and the rule lists in
      tests.
- [x] Make storage close wait for a running statistics collection; test it.
- [x] Leave a statistics pass denied by memory out of the statement instead of failing it; test it.
- [x] Base the one-rule plan tests on the default rules without the three estimate rules.
- [x] Spec deltas: `optimizer/rules`, `python/embedding`, `storage/derived-structures`.
- [x] Drafts 541 (bi16), 536 (q8's negated share), 537 (bi17 at SF1), 538 (statistics passes
      under a full budget); the flaky degree-moment allocation test is upstream draft 532.
