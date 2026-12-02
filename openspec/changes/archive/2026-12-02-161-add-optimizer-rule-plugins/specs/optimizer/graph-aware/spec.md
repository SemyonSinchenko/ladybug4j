# Spec Delta

## MODIFIED Requirements

### Requirement: Native pass order
The optimizer's default pass sequence SHALL be the native `v0.22.1` `Optimizer::optimize` passes in native order. A database configuration MAY add opt-in and user rules (`optimizer/rule-plugins`) before or after passes of this sequence; such a configured sequence is not a departure under this requirement, keeps every semantic ordering constraint below, and is disclosed in the trace. Each pass is implemented, partial, or a placeholder. Optimizer-specific steps SHALL sit at fixed, documented positions in this sequence. A change MAY reorder, repeat, or insert passes, or move an optimizer-specific step, when its design records why, with a measurement of the plans the departure changes; the resulting sequence SHALL be fixed and deterministic, and the optimizer fixture manifest SHALL record each departure from native order with the change that made it. These semantic ordering constraints SHALL hold in every sequence: every flatten is stripped before the rewrites and factorization is reconstructed after every pass that adds, removes or replaces an operator (the aggregate-key-dependency pass and the unnecessary-distinct removal included), so no flatten is placed for a removed operator; the validation checkpoints keep their positions under "Validation checkpoints"; and every sequence preserves results under "Optimization preserves results".

#### Scenario: Pass list matches native
- **WHEN** the optimizer's pass list is compared with the native pass order recorded in the optimizer fixture manifest
- **THEN** every native pass appears once, in native order, with its native name and its status, except where the manifest records a departure with the change that made it

#### Scenario: Factorization follows distinct removal
- **WHEN** the pass list is read
- **THEN** the factorization rewrite runs after the aggregate-key-dependency pass and the unnecessary-distinct removal, so no flatten is placed for a removed distinct, and in the default sequence it runs before the unnecessary-order-by removal, as in `v0.22.1`

#### Scenario: Departing sequence keeps results
- **WHEN** a test optimizes the 30 benchmark queries with a sequence that repeats a pass or moves one to a later position, keeping the semantic ordering constraints
- **THEN** every optimized plan passes the checkpoints, returns the reference result, and has the same explain text and trace on every run

#### Scenario: A configured sequence keeps the default order
- **WHEN** the pass list of a database with one opt-in rule and one user rule enabled is compared with the default sequence
- **THEN** removing the two rules from it gives the default sequence in its order
