# Spec Delta

## ADDED Requirements

### Requirement: Range selection on a chunk
A chunk SHALL install the range selection `ALL(start, count)` on its state-owned selection without allocating, and every operator SHALL treat a range selection like the dense form over the same positions. Restoring a saved range selection and limit or skip edits of a range selection SHALL keep the range form.

#### Scenario: Range serving allocates nothing
- **WHEN** a chunk serves every two-row range of a 2,048-row batch in turn, warm
- **THEN** no heap, native or arena allocation happens

#### Scenario: Operators honour the start
- **WHEN** the processor suite runs with every fitting source batch emitted as `ALL(17, n)` over vectors whose first 17 rows hold garbage
- **THEN** every test passes

#### Scenario: Saved range restored
- **WHEN** an `ALL(3, 5)` selection is saved, overwritten and restored
- **THEN** the restored selection is `ALL(3, 5)`
