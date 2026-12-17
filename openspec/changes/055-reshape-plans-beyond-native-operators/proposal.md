# Proposal

Draft stub from change 013-5 (2026-12-17); the maintainer places it in the order table.

Depends on: 013-5-add-optional-catalog-rules (candidates C4, C6, C8, C18, C29, C38, C39, C44, deferred there).

## Why

013-5 kept the opt-in measurement setting for node-scan morsels (design D1) and found no upper bound for these
plan-shape candidates within its scope. Each needs its own rule or operator and its own measurement. Evidence,
kept from the 013-5 proposal unless stated:

- C4 dependent factorization groups and multi-parent extend: after model A the degree-1 filter was still 6.6x
  native (legacy 129 D4, fan-out database, one CPU).
- C6 top-k into ordered adjacency: none; the generated top-k stage was neutral (legacy 136).
- C8 and C44 late materialization beyond scans and across joins and top-k: in-scan late materialization took q20
  SF1 from 203 to 7.8 ms (legacy 126); scenario `node-project` 0.19x and `hub-project` 1.22x native (005 smoke).
- C18 costing property reads, flatten, rebuild and blocking state: native cost terms only.
- C29 smaller plan-shape items (neighbour-node predicates before their scan, per-arm LIMIT in UNION, literal typing
  by context, and the rest of the 013-5 list): none measured.
- C38 multi-hop semi-join reduction with word-level masks: one-hop SIP mask tests are 14-29 % of LDBC q02/q04/q12
  (007 cause 3).
- C39 literal pre-processing: 013-4 profiles (AWS host A, scenario-medium and LDBC SF1, one session) found
  `str-edge-contains` dominated by string column decode rather than the `CONTAINS` kernel, and q05 at 8-12 ms, so
  needle tables were not worth a rule there; low-cardinality comparisons in the dictionary domain stay open.

## What Changes

For each candidate: an upper bound by hand-rewritten plans or a forced switch on the 005 matrix first; a rule of the
opt-in catalog, with the scenarios where it pays and where it does not, only where the bound pays.
