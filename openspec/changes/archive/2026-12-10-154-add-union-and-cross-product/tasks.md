## 1. Cross product

- [x] 1.1 `FactorizedTableScan` reader states over a given cursor, `RowRanges.reset` and `empty` (D1)
- [x] 1.2 Physical `CrossProduct`, its mapping, the implemented support entry, Python error map (D1)
- [x] 1.3 Former rejection tests turned into result tests: optional leg, uncorrelated subquery, match after an aggregate, disconnected patterns

## 2. UNION

- [x] 2.1 Parser arms and flags, retired code 40, regenerated corpus (D2)
- [x] 2.2 Binder union checks and flag, `TimeRespectingRewrite` (D2)
- [x] 2.3 Logical `Union`, planning, per-arm validation, every operator switch (D2)
- [x] 2.4 Union-arm collectors and the union scan (D2)
- [x] 2.5 Tests: union all, union, arms of different shapes, an arm with a limit, binder errors, plan shape, explain

## 3. Gates

- [x] 3.1 Support matrix, build manifest, `checkFormat`, `check` on AWS, `openspec validate`
