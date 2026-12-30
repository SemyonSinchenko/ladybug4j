# Proposal: Read constant string dictionaries and deleted-prefix node groups

Status: draft stub, from the audit of upstream LadybugDB issues against ladybug4j (2026-12-30). Toy repros were run on a database built by native v0.22.1 and read by ladybug4j; not implemented; unplaced.

## Why

Two native v0.22.1 layouts that ladybug4j rejects, so valid databases fail to scan or to open.

- **Constant dictionary data body (upstream #692).** Any STRING column chunk whose dictionary bytes
  are one repeated byte fails: a node table whose only key is `'A'`, or five rows all `'aa'`
  (`FormatException: dictionary data body uses CONSTANT with 1 values but must be uncompressed`).
  At the tag, `GetCompressionMetadata::operator()` (`column_chunk_metadata.cpp:61`) picks CONSTANT
  whenever min == max for any physical type, so a one-byte-repeated uint8 data body is CONSTANT with
  n values and no pages; `Column.openSingle` accepts only an uncompressed body there. Single-letter
  codes and `'Y'`/`'N'` flags hit it.
- **Node group whose leading rows were deleted (upstream #1085).** Create 5,000 rows, CHECKPOINT,
  delete all, CHECKPOINT, insert 3,000, CHECKPOINT: open fails with `first chunked group starts at
  row 5000 instead of 0` (`NodeGroup.open`). Native `NodeGroup::scanInternal` (`node_group.cpp:325`)
  treats rows `[0, startRowIdx)` as deleted.

## What Changes (candidate)

1. Decode a CONSTANT dictionary data body as n copies of its byte through the generic codec path;
   keep rejecting codecs not verified at the tag. Record the fact in
   `fixtures/native-v49/provenance/`.
2. Accept a first chunked group with `startRowIdx > 0`: rows below it are absent (no rows, masks and
   zone maps offset from the group base); later groups keep the contiguity check. Verify the
   serialized field at the tag.
3. Committed native-v49 fixtures for both layouts (one-character strings, a repeated-character
   dictionary, a deleted-prefix node group) with scan, count, min/max and filter tests.

## Scope

storage (`Column`, `NodeGroup`), fixtures/native-v49. High severity: valid native databases fail.
