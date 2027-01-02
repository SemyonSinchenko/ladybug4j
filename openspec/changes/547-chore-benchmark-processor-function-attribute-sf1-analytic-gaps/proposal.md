# Proposal: attribute the unowned analytic gaps of the 2027-01-02 benchmark run

Status: draft stub, from the benchmark analysis of 2027-01-02 (ladybug4j 53a9826); not implemented; unplaced.

## Why

The benchmark run (`aws-all10-main`, `aws-all10-temporal`, m7a.4xlarge, 16 CPUs, warm, adaptive
codegen) leaves analytic queries an order of magnitude behind DuckDB that no change owns. Each
needs a profile before a fix can be drafted:

| query | scale | ladybug4j ms | best ms (engine) | ratio |
|---|---|---:|---:|---:|
| custom/strings s3 | SNB SF1 | 1,410 | 38.5 (duckpgq) | 37x |
| custom/degrees d3 | SNB SF1 | 388 | 27.0 (duckpgq) | 14x |
| custom/decimal dc1 | temporal SF10 | 30.2 | 2.9 (duckpgq) | 10x |
| custom/decimal dc3 | temporal SF10 | 105.9 | 7.3 (duckpgq) | 15x |
| custom/decimal dc6 | temporal SF10 | 227.2 | 19.6 (duckpgq) | 12x |
| custom/temporal a03 | temporal SF10 | 75.2 | 6.9 (duckpgq) | 11x |
| custom/temporal a06 | temporal SF10 | 64.5 | 9.9 (duckpgq) | 6.5x |
| custom/temporal a09 | temporal SF10 | 143.7 (Bolt 409.7) | 17.9 (duckpgq) | 8x |

What is known: s3 at SF0.1 probes 746K rows in its main pipeline (string predicates over message
content); d3 is a `UNION ALL` of five degree aggregates (each a full relationship scan; native
482 ms, so a native-shaped plan is not enough); dc1/dc3/dc6 are DECIMAL sums and casts over one
table; the a-series are aggregates over temporal properties of relationships (draft 443 owns
relationship-column filtering before decoding neighbours, which may cover a11–a13 only). a09 over
Bolt is 2.9x its Arrow time, so result transfer over Bolt also costs there.

## What Changes (candidate)

1. Profile each query at SF1 on the laptop (correctness and attribution only) with the
   `--profile` runner and JFR; record the dominating pipeline and operator.
2. For each, either fold it into an owning draft (443, 434, 455, or string or
   decimal kernel work) or draft a fix with the evidence.
3. Close this stub when every row has an owner.

## Capabilities

### Modified Capabilities
- none (attribution only)

## Impact

None in code; new or updated drafts.
