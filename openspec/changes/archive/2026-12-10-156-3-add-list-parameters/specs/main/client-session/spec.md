## ADDED Requirements

### Requirement: List parameter setter
A session SHALL set a list parameter from primitives only: the list as nodes in pre-order, with per node a kind (null, `BOOL`, `INT64`, `DOUBLE`, `STRING` or list), a list node's element count, the integer or floating value, and the node's running end in one UTF-8 byte array holding the strings. The element type SHALL follow native's typing of a list parameter, as the requirement "Parameter binding" states. A null array, a malformed encoding, invalid UTF-8, or elements native cannot join SHALL fail with the invalid-argument client error, the latter with native's message `Runtime exception: Cannot convert Python object to Lbug value : <type>  is incompatible with <type>`, and leave the set unchanged. The list SHALL be held as primitive arrays per nesting level, so its heap objects do not grow with its length.

#### Scenario: Typed list
- **WHEN** a set holds `p` as the nodes of `[1, null, "é"]` and `UNWIND $p AS x RETURN x` is prepared with it and run
- **THEN** the rows are the strings `1`, null and `é`

#### Scenario: Mixed list
- **WHEN** the nodes of `[1, true]` are set
- **THEN** the setter fails with the invalid-argument error and native's incompatible-types message, and the set is unchanged
