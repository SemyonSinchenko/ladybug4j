## ADDED Requirements

### Requirement: Constant list membership fuses as comparisons
Lowering SHALL lower `LIST_CONTAINS(LIST_CREATION(c1, ..., cn), x)`, with 1 to 16 non-null constants of `x`'s type, a type the binder's comparison rewrite admits (binder/query-binding "Short constant lists bind as comparisons"), as the calls `x = c1 OR ... OR x = cn` of the existing `EQUALS` and `OR` definitions, so the region fuses. A longer list, a null element or another element type SHALL keep the list kernel and its fusion boundary. Generated memberships SHALL equal the list kernel's values and validity under every selection form.

#### Scenario: A twelve-constant list fuses
- **WHEN** a region projects `x IN [0, 3, ..., 33]` over an `INT64` column with nulls, or `s IN` five strings over a `STRING` column with nulls, under each selection form
- **THEN** its stage IR holds one `EQUALS` per constant and no unsupported node, it compiles, and its output equals the scalar list kernel's

#### Scenario: Longer and null-element lists keep the boundary
- **WHEN** the list holds 17 constants or a null element
- **THEN** the root stays the unsupported `LIST_CONTAINS` node with its reason
