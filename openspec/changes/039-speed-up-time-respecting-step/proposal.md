# Proposal

Depends on: 009-fuse-decode-word-at-a-time (archived).

Status: draft stub from change 009 (2026-12-15); the maintainer places it in the order table.

## Why

The time-respecting step spends 57-60 % in relationship-column decode and 17-18 % in a level heapsort (legacy
150.1, async-profiler, temporal medium, 1 worker, one fork). Change 009 listed both levers and dominance across
levels (150.1) but did not re-profile the temporal workload; its decode changes (staged bit-unpack, block-aligned
spans) reach the step's column decode only where it goes through `Column` spans.

## What Changes

- Re-profile temporal A/B on the 009 tree; then, where the share is confirmed: the step's column decode through the
  shared run decode, a radix or counting level sort, and dominance across levels, each with its own gate.

## Impact

`processor` recursive and temporal operators, `storage` relationship scans.
