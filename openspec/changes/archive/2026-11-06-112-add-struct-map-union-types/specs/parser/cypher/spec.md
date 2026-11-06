# Spec Delta

## ADDED Requirements

### Requirement: Pinned struct literal and named argument transformation
The parser SHALL transform a struct literal `{name: expr, ...}` into `STRUCT_PACK`, with each field named by its symbolic name or its unescaped string-literal key, in source order. A named function argument `name := expr` SHALL become an ordinary child of its function that carries `name` as its native optional-argument name and alias. Raw names and spans SHALL follow the pinned transformer.

#### Scenario: Struct literal fields
- **WHEN** ``RETURN {a: 1, "b c": 'x', `d e`: [1]}`` is parsed
- **THEN** the projection is `STRUCT_PACK` with children `1`, `'x'`, `[1]` named `a`, `b c` and `d e`, and native raw name and span

#### Scenario: Named arguments
- **WHEN** `RETURN union_value(age := 36), struct_pack(a := 1, b := 2), size(x := [1])` is parsed
- **THEN** each named argument is a child in source order that carries its name, and no unsupported named-argument diagnostic is raised

#### Scenario: No map literal syntax
- **WHEN** `RETURN map(['a'], [1])` is parsed
- **THEN** it is an ordinary call of the function `MAP`, because the pinned grammar has no map-literal expression
