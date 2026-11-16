# Spec Delta

## ADDED Requirements

### Requirement: Generated stages share the interpreter's loop facts
A generated stage SHALL use the same per-batch facts as the interpreted kernels for its dense loops, padded validity word loads and stores included, so that a loop-shape improvement of the interpreted kernels applies to generated stages through the emitter.

#### Scenario: Padded bitmaps in a generated filter
- **WHEN** a generated filter stage runs over vectors whose bitmaps carry the padding
- **THEN** its dense loop loads and stores validity a word at a time without an end-of-buffer branch, as the interpreted kernel does
