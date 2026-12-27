# Proposal: Field-wise and nested hash-join keys

Status: draft stub from change 321 (2026-12-27); scope to be designed. Change 397 (2026-12-27) already maps nested value keys when every probe key is flat (correlated collected lists, `KeyShape.storedOrNull`); what remains is below.

## Why

Change 321 maps value-keyed joins on scalar keys of one type and rejects with
`LBJ-processor-hash-join`:

- correlated INTERVAL keys (the same expression on both sides). Join equality compares INTERVAL
  normalized (decision of change 144), but a correlated value is re-read from the build side, so
  "1 month" would answer for "30 days" in calendar arithmetic. Change 144 left this obligation
  unowned: correlation must compare INTERVAL by all three fields;
- nested keys (LIST, STRUCT, MAP, UNION and ARRAY values), and extension-type keys once change 333
  introduces them;
- keys whose probe and build types differ.

## What Changes

- A field-wise key equality for correlated keys (INTERVAL first), in the hash table's key
  comparison and in the distinct that feeds an expressions scan.
- Nested keys with an unflat probe key (change 397 rejects them at mapping).
- Mismatched key types cast to the common type, or bind-time rejection.

## Capabilities

### Modified Capabilities
- `processor/id-hash-join`, `processor/hash-table`

## Impact

`processor` join and hash-table code.
