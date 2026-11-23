## ADDED Requirements

### Requirement: Hand-written hot method size
Every method of a listed hand-written hot class (operators, storage decode, hash table, aggregate, sort and selection loops in `processor`, `storage`, `common` and `function`) and of its nest members SHALL compile to at most 1,000 bytes of bytecode, the budget recorded next to the architecture check, which reads the class files without an agent. Constructors and class initializers are not checked, and generated code keeps its own budgets. A change that adds a hot class SHALL add it to the list.

#### Scenario: Oversized hot method fails
- **WHEN** a method of a listed hot class, or of one of its nested classes, compiles to more than 1,000 bytes of bytecode
- **THEN** the architecture check fails naming the class, the method with its descriptor, and its size

#### Scenario: Planted canary
- **WHEN** the check runs over a planted class with a method one byte above the budget, a method exactly at the budget, and a constructor above the budget
- **THEN** it reports exactly the method above the budget

#### Scenario: Listed class disappears
- **WHEN** a listed hot class is renamed or removed without updating the list
- **THEN** the architecture check fails naming the missing class
