# Proposal

Depends on: 132-analyze-memory-checks-and-jit-in-hot-paths (finding F5, the reverted fix X1).

## Why

`ValueVector.appendUtf8` and `commitUtf8` write the new cursor into every offset entry after the
appended rows, up to the capacity, so that later rows read as empty and offsets stay monotonic for
any window; a batch reset then zeroes all 2,049 entries. A writer that appends one row at a time
pays O(capacity) per row. The one-row primary-key lookup (change 127) does exactly that for string
values, and on q17 the zeroing alone was 21 % of execution samples (change 132 F2, F5). Change 132's
attempt to bound only the reset (X1) saved nothing, because the tail writes keep the whole buffer
dirty, and was reverted.

## What Changes

- **Lazy tail:** a UTF-8 vector records the last offset entry its appends wrote; appends write only
  their own rows' end offsets. Any path that exposes entries past that point - a view or write view
  whose window reaches past it, the raw offset accessors, publication and export - first fills them
  with the cursor, once.
- **Bounded reset:** a batch reset zeroes only the entries up to that point.
- **Tests:** every raw reader sees monotonic offsets for any window after single-row appends; a
  single-row append and reset cost does not grow with the capacity (allocation-free, counted entry
  writes); the q17 lookup path before and after on AWS.

## Capabilities

### Modified Capabilities

- `common/vector-memory`: UTF-8 appends and resets proportional to the rows written.

## Impact

- `common/vector` (`ValueVector`, `VectorView`, auxiliary buffers), the raw offset readers in
  `storage`, `function`, `processor` and the Arrow export.
