# Proposal

Depends on: 124-5-restore-native-join-order-parity (so `b02` is measured on native's plan); the
archived hash aggregate (changes 36, 43, 44).

## Why

The change 124.1 follow-up attribution of temporal `b02_fan_in_window_ctl` (local, scale
`small`) found that its `COUNT(DISTINCT …)` hash aggregate keeps about 144 bytes per distinct
entry:

| Fact | Value |
|---|---|
| Distinct entries | 9,816,287 |
| `aggregate_state_bytes` | 1.41 GB |
| Distinct key | INT64 + TIMESTAMP + INTERNAL_ID, 32 bytes |
| Native-like layout (key + hash + chain link) | about 48-56 bytes |
| Worker-directory resets | `aggregate_resets` = 25 |

The resets suggest that repeated per-worker pre-aggregation duplicates entries before the merge.
At `medium` the same aggregate needs about 14 GB, so even native's join order (change 124-5)
leaves `b02` above 4 GiB of state, which no longer fails by default but still exceeds the old cap and wastes memory. Spilling (change 139) would make it complete, but only
after writing gigabytes it does not need to hold.

The cause is not yet attributed between the following:
- entry layout: slot widths, padding, per-entry hash or link width, and directory load factor;
- duplication across worker pre-aggregation and the partition merge;
- geometric growth slack.

## What Changes

- **Measure.** Record bytes per distinct entry by component (keys, hash, link, directory, slack,
  duplicates across resets) for the `b02` shape and for a single-INT64 distinct, in the aggregate
  profile.
- **Fix the dominant components.** For example: pack the keys at their physical widths, size the
  directory to native's load factor, and let reset pre-aggregation hand over partitions rather than
  copy them. Follow the "Arrow-shaped aggregate state" and "Bounded worker pre-aggregation"
  requirements.
- **Tests:** an allocation test that pins bytes per entry on a seeded input, and the existing
  worker, partition, and reset sweeps.

## Non-goals

- Spilling (change 139).
- Join-order changes (change 124-5).

## Capabilities

### New Capabilities

None.

### Modified Capabilities

- `processor/hash-aggregate`: a new requirement bounding distinct-state bytes per entry, and a new
  profile counter for them.

## Impact

- The `processor` hash aggregate and hash table code, its profile, and tests.
- No `support-matrix.json` entry changes status.

The bound in the spec delta (twice the key width plus 16 bytes per entry) is provisional: task 1.1
measures the components, and the maintainer confirms or adjusts the bound before task 2.1.
