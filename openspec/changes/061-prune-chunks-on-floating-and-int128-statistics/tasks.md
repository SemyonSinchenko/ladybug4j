# Tasks

## 1. Workload

- [x] 1.1 `generate.py`: `Account.seen DOUBLE`, `seq INT128`, `level DECIMAL(38, 3)` in load order; probes `node-zone-double-1e-3`, `node-zone-double-5e-1`, `node-zone-int128-1e-3`, `node-zone-decimal-1e-3`; pins regenerated

## 2. Implementation

- [x] 2.1 `ColumnPredicate.Domain` (`INTEGER`, `FLOATING`, `WIDE`), `compareFloating`, `compareWide`, primitive range checks with IEEE rules; `ColumnPredicateSet` primitive checks
- [x] 2.2 `Column.Segment.skippableBy` switches on the physical form; merged floating and wide bounds in `zoneMapProvesIrrelevant`
- [x] 2.3 `PredicateForms.isConstantOfType`; `PhysicalMapper.columnPredicate` evaluates a literal cast to the property's type with `ConstantFolder` and maps `DOUBLE`, `FLOAT`, `INT128` and `DECIMAL` constants; `ConstantFolder` public with support entry `LBJ-binder-constant-folder` and its architecture-map row
- [x] 2.4 Tests: `FloatingAndWideZoneMapFixtureTest` (fixtures `floats-db`, `exact-db`, `UINT128` never skips), `ZoneMapPropertyTest` floating and wide cases, `ZoneMapHintMappingTest`
- [x] 2.5 Spec deltas: ADDED "Zone maps over floating and 128-bit statistics" (storage/provider-contract), MODIFIED "Zone-map predicate hints" (optimizer/rules)
- [x] 2.6 Draft 088 (comparisons through order-preserving property casts)

## 3. Measurement and gates

- [x] 3.1 LDBC and LSQB plan identity at SF0.1 (design D4)
- [ ] 3.2 `gate-061-floating-and-wide-zone-maps` and `gate-061-ldbc-sf1` on AWS c7i.4xlarge (design D4)
- [ ] 3.3 `checkFormat`, `check`, `slowCheck`; support matrix and build manifest
