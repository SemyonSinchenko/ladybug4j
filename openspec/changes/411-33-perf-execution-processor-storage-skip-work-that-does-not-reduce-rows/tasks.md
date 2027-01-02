## 1. Audit (done 2027-01-02)

- [x] 1.1 Corpus profiles (laptop) and AWS cells for steps 1-4 and the top-k threshold (design.md "Audit").
- [x] 1.2 Close steps 1-4 with their numbers; draft 531 for the owned-predicate compaction loss.

## 2. First top-k boundary

- [ ] 2.1 `OrderBySink`: split the first-reduction threshold `max(one vector, 2k)` from the later threshold
  `max(5 vectors, 2k)`; the spill rule (`topKSpills`) keeps five vectors.
- [ ] 2.2 Tests: the spec scenario "A short input gets a boundary" (interpreted and generated, 1 and 4
  workers); `OrderByOperatorTest` spill-rule cases unchanged; top-k equals the full sort's window with
  reductions at both thresholds, with nulls, ties and NaN; allocation budget of the top-k sink unchanged.
- [ ] 2.3 Laptop: `ic02` profile shows boundary rejections at the flatten; IC shapes equal checksums.

## 3. Gate and archive

- [ ] 3.1 AWS gate (proposal "Gate"): IC shapes, scenario top-k, LDBC regression, LSQB; 1 and 8 workers,
  4 forks, twin; fallback form measured if `ic07`/`ic08` lose.
- [ ] 3.2 checkFormat, check, slowCheck, manifest, binary pin, diff check; stage seed if it changed.
- [ ] 3.3 Archive: decisions (steps 1-4 closed with the audit's numbers, step 5's rule), measurements.
