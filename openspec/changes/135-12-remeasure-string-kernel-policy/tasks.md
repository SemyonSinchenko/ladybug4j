# Tasks

## 1. Measure

- [ ] 1.1 Find the spec and decision record that hold the string kernel policy; list the table's buckets.
- [ ] 1.2 `StringKernelBenchmark` at the grid preset with the GC profiler on AWS (every bucket; with and without nulls; `ALL` and `INDEXED`); record time and allocation per operation in design.md.

## 2. Update

- [ ] 2.1 Update the measured table, its measurement ID and comment; a bucket chooses the vector path only where it wins and allocates nothing per row.
- [ ] 2.2 Policy tests per bucket; allocation-budget test for every bucket that now chooses the vector path; update the kernel decision record.

## 3. Finish

- [ ] 3.1 Spec delta; run `checkFormat`, `check`, `git diff --check`; regenerate `support-matrix.json` and `build-manifest.json`; archive with the delta synced.
