# Design

## Context

Change 135 session report, item 8, and the maintainer's confirmation (2026-11-17). Data: host C of
change 135's session.
- The cells' console logs, which print each query's median as it finishes:
  `temporal-large-native-t1.log`, `-native-t7.log`, `-interpreted-t1.log`.
- The shared `lsqb-temporal/temporal-large/workers/` directory.
- The temporal `medium` result documents.

## Decisions

### D0. The `large` finding was a cell-pairing error (2026-11-19)

Evidence:
- In `workers/`, `q2-native-fork1-spec.json` (`a01_window_sum_1pct_ctl`) has `threads: 7`. Its
  outcome's median is 5359 ms, which is the seven-worker cell's logged median; the one-worker cell
  logged 33478 ms.
- The outcome file was written at 03:03, after the one-worker cell; the Ladybug4j one-worker outcome
  was written at 00:13.
- Native's per-transfer cost "at `large`" in change 135's report, 54 ns, is 5359 ms over 100 M
  transfers, the seven-worker time. The one-worker time is 335 ns, matching `medium`'s 317 ns.

Corrected table (one worker, milliseconds, medians):

| query | native `medium` | Ladybug4j `medium` | native `large` | Ladybug4j `large` | native growth | Ladybug4j growth | ratio `medium` | ratio `large` |
|---|---|---|---|---|---|---|---|---|
| a01_window_sum_1pct | 279 | 1193 | 2798 | 11057 | 10.0 | 9.3 | 4.27 | 3.95 |
| a01_window_sum_1pct_ctl | 3171 | 1319 | 33478 | 12416 | 10.6 | 9.4 | 0.42 | 0.37 |
| a02_window_count_10pct | 322 | 873 | 3532 | 8160 | 11.0 | 9.4 | 2.71 | 2.31 |
| a02_window_count_10pct_ctl | 215 | 430 | 2245 | 4140 | 10.4 | 9.6 | 2.00 | 1.84 |
| a03_window_sum_50pct | 3314 | 2400 | 33351 | 23806 | 10.1 | 9.9 | 0.72 | 0.71 |
| a03_window_sum_50pct_ctl | 5709 | 2325 | 56101 | 22088 | 9.8 | 9.5 | 0.41 | 0.39 |
| a05_velocity_7d_ctl | 234 | 414 | 2156 | 4114 | 9.2 | 9.9 | 1.77 | 1.91 |
| a06_risk_score_case | 2645 | 3216 | 27906 | 29066 | 10.6 | 9.0 | 1.22 | 1.04 |
| a06_risk_score_case_ctl | 2297 | 4739 | 21603 | 43722 | 9.4 | 9.2 | 2.06 | 2.02 |
| b01_relay_pair_ctl | 2897 | 4390 | 28178 | 37555 | 9.7 | 8.6 | 1.52 | 1.33 |
| c03_paths_k2_endpoints_ctl | 142 | 38 | 593 | 162 | 4.2 | 4.2 | 0.27 | 0.27 |

Ladybug4j / native at `large`, geometric mean over these 11 queries:
- 1.09 against native's one-worker cell;
- 7.24 against the seven-worker cell. Change 135's 5.37 used a 10-query subset of that mixed
  pairing.

At `medium` the geometric mean is 0.64 over 20 queries. The difference from 1.09 is the query set:
the 11 that finished at `large` include the queries where Ladybug4j is slower (`a01`, `a02`,
`a06_ctl`). Per query, the ratio is the same at both scales (0.27-4.27 against 0.27-3.95).

Native's `DECIMAL` arithmetic (`a01`-`a03` `_ctl`, about 330 ns per transfer at both scales) explains
the queries where Ladybug4j wins. Change 135's typed experiment already showed it.

Decision (agent, under the maintainer's away authorization): the investigation (former D1-D3) is
dropped. This change fixes the two harness defects behind the error instead.

### D1. Fork outcomes per result file

`BenchmarkRunner` and `native_runner.py` put fork specs, outcomes and logs in
`workers/<result file stem>/`. Every reader in the kits skips any path containing `workers`, so
the nesting changes nothing else.

### D2. Cut cells keep finished queries

`session.salvage_cut_cell(out)` runs when a runner step fails or is cut and `out` does not exist.
- It reads every finished fork's spec and outcome from `workers/<out stem>/`.
- It writes a result document with `partial: true`. Per query it holds name, mode, status, message,
  rows, the warm statistics over all finished forks' measured runs (with `forkMedianNanos`), and
  the fork count.
- `Session.native`, `Session.bench`, `Checkpoint.bench` and `Checkpoint.native_cell` call it.

A smoke test on benchmark-small (a Java cell with two forks and a native cell, result documents
removed, then salvaged) reproduced the full documents' medians exactly.
