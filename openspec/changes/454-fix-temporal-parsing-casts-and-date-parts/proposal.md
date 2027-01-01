# Proposal: Fix temporal parsing, casts and date parts

Status: draft stub, from the audit of upstream LadybugDB issues against ladybug4j (2026-12-30). Toy repros were run on a database built by native v0.22.1 and read by ladybug4j; not implemented; unplaced.

## Why

| upstream | query | expected | ladybug4j |
|---|---|---|---|
| #1913, #1981 | `CAST('2020-01-01 00:00:00.123456789' AS TIMESTAMP_NS) > CAST('...00.123456' AS TIMESTAMP_NS)`; compare with `timestamp(...)` | true | false: parsed as microseconds then x1000; the TIMESTAMP_NS minimum overflows |
| #1912 | `CAST(timestamp('1969-12-31 23:59:59.5') AS TIMESTAMP_SEC)` | 1969-12-31 23:59:59 | 1970-01-01 00:00:00 (truncating division) |
| #705 | `date_part('dow', date('1933-12-12'))` | 2 (0 = Sunday) | 3 (native 2) |
| #1909 | `date_part('hour', to_hours(25))` | 25 | 1 (modulo 24) |
| #1910 | `make_date(-5, 6, 15)` then decade | BC dates | "Date out of range" |
| #1911 | `time_bucket(interval('1 day'), date('294247-12-31'))` | that date | out of DATE range (computed in microseconds) |
| #1914 | `CAST('294247-01-10 05:00:54.775807+01' AS TIMESTAMP_TZ)` | the maximum | parse error (6-digit year with offset) |

## What Changes (candidate)

1. Parse nanosecond digits directly for TIMESTAMP_NS and check its range in nanoseconds.
2. Floor division for negative epochs in every coarsening cast.
3. Day-of-week 0 = Sunday for all dates, including pre-1970; interval hour part without modulo
   (check minutes and seconds against native).
4. BC years in make_date; time_bucket over DATE without the microsecond detour; 6-digit years with
   offsets in TIMESTAMP_TZ.
Unit tests around the epoch, the type ranges and BC dates.

## Scope

function (temporal kernels and casts). Runtime casts of temporal and DECIMAL values to STRING exist since change 396.
