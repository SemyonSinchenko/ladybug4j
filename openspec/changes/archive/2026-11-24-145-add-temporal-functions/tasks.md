## 1. Decisions and evidence

- [x] 1.1 Resolve the open question on `date_trunc` over `DATE` with the maintainer and update the design and spec delta
- [x] 1.2 Commit the Spark-derived expected values as unit-test data, with the Spark version named in the test source

## 2. Session zone

- [x] 2.1 Add the bounded per-zone offset table with exact 400-year mapping, and tests against `ZoneRules` for gaps, overlaps, far past and far future
- [x] 2.2 Add the per-connection zone to `Connection`, the client session and the Python `Connection`, with validation
- [x] 2.3 Fix the zone into bound statements, re-bind on a change, and include it in every plan and stage cache key
- [x] 2.4 Make `TIMESTAMP_TZ` casts and `TIMESTAMP_TZ ± INTERVAL` zone-aware, with their own overloads

## 3. Definitions

- [x] 3.1 Date part, accessors, names and truncation definitions, with constant units bound as literals
- [x] 3.2 Calendar helpers, n-ary `greatest`/`least`, `time_bucket`
- [x] 3.3 Epoch conversions and checked interval constructors
- [x] 3.4 `DATE ± INT64` and run-time string casts to and from INTERVAL
- [x] 3.5 Spark pattern compiler, `date_format`, `to_date`, `to_timestamp`
- [x] 3.6 Time zone functions and per-query `current_date`/`current_timestamp`

## 4. Binder and tiers

- [x] 4.1 Register overloads, constant resolution and folding, and binder corpus entries marked `beyond-native`
- [x] 4.2 Cover every definition in the row oracle, interpreted kernels and fused stages, with a seeded differential
- [x] 4.3 Add allocation-budget tests for zone-aware and extraction kernels

## 5. Finish

- [x] 5.1 Regenerate `support-matrix.json` and `build-manifest.json`
- [x] 5.2 Run `checkFormat`, `check`, the Python tests and `git diff --check`
- [x] 5.3 Validate, sync the deltas and archive the change
