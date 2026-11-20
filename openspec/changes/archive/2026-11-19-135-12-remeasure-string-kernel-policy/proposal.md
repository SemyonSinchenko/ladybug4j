# Proposal

Depends on: 135-10-rebaseline-native-gap (follow-up F2); stage 15 (the string kernel policy and
its measured table); 124.9 (kernel decision records in `docs/not-for-humans/kernel-decisions.md`).

## Why

`StringKernelPolicy` chooses between the vector and scalar paths of the ASCII `EQUALS` and
`CONTAINS` kernels from a measured table recorded at stage 15 (`smoke-20261026`). The table says the
vector path loses everywhere except `EQUALS` at 100-128 bytes, and its comment says the masked
tail loads allocate per row on that JDK. Change 135.10 re-ran `StringKernelBenchmark` (smoke
preset, one AWS host), vector against scalar:

| shape | now | table |
|---|---|---|
| `EQUALS` 8, 20, 32, 40, 100, 128 | vector 1.82x, 1.21x, 2.10x, 2.82x, 1.24x, 2.36x faster | loses at 8 and 20-40 |
| `CONTAINS` 8:3 | vector 1.47x slower | agrees |
| `CONTAINS` 32:3, 32:20 | vector 1.30x, 1.13x faster | loses |
| `CONTAINS` 128:3, 128:20 | vector 4.43x, 4.83x faster | loses |

So the vector path is not chosen where it now wins. End to end the effect is small (string
predicates are 0-1.9 % of the LDBC queries, change 132), but the table is the policy's evidence and
it is stale.

## What Changes

- **Re-measure** `StringKernelBenchmark` at the grid preset with the GC profiler, on one AWS host
  (with the next AWS session that runs anyway), for every bucket of the table, with and without
  nulls and for the `INDEXED` selection form.
- **Allocation first:** a vector shape that allocates per row stays scalar whatever its time (hot-path
  allocation budget); the benchmark's GC profiler and an allocation-budget test decide it.
- **Update** the measured table, its measurement ID and its comment, and the kernel decision
  record of the string kernels with the numbers. A bucket where the vector path wins without
  allocating chooses it.
- **Tests:** the policy's tests pin the new decisions per bucket; differential tests of vector
  against scalar already exist and keep running for every bucket.

## Non-goals

- New string kernels or new buckets. Dictionary-domain predicates (change 135, former 150: no win).

## Capabilities

### Modified Capabilities

- `function/string-kernels` (or the spec holding the policy, decided in tasks): the measured table's
  values and decisions.

## Impact

- `function/string` (StringKernelPolicy, its tests), `docs/not-for-humans/kernel-decisions.md`
  (the string kernels' record), one JMH run on AWS.
