## ADDED Requirements

### Requirement: Definitions read no vector or segment
A per-value definition SHALL NOT read a vector, view, lease or segment itself: its compiled method SHALL name no vector, view or memory-lease type in its descriptor or code, SHALL invoke no `MemorySegment` method, and SHALL take a `MemorySegment` only as the segment of a string's (segment, offset, length) triple. Bounded borrowed structural access of `LIST`, `ARRAY`, `STRUCT`, `MAP` and `UNION` operands stays allowed. Operand access belongs to the loops that call the definition.

#### Scenario: Definitions read no vector or segment
- **WHEN** the architecture test scans the compiled methods of every definitions class
- **THEN** no method names a vector, view or memory-lease type in its descriptor or in any member, type or call-site reference of its code, none invokes a `MemorySegment` method or reads a `MemorySegment` field, and every `MemorySegment` parameter starts a (segment, `long` offset, `int` length) triple

#### Scenario: The scan catches a planted violation
- **WHEN** the same scan runs over a test-only definitions class whose methods read a view, read a byte from a string segment, take a lone segment, and reach the view of a structural access
- **THEN** it reports each of the four methods, and it reports nothing for a test-only class whose definitions only take primitives, pass a string triple on, and use structural access by position
