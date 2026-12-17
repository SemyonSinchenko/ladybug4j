## ADDED Requirements

### Requirement: Closed child scopes leave their parent
A scope SHALL keep only its open children registered: a child that closes SHALL leave its parent's registration at once, so the scope objects a long-lived scope holds scale with its open children, not with every run, block or read-back it ever opened. Closing the parent SHALL still close every child that is open.

#### Scenario: Closed children leave a long-lived parent
- **WHEN** an operator scope creates ten thousand child scopes, one per run, closes all but one, and then closes
- **THEN** only the open child stays registered with the operator scope, and the operator's close closes it and its owner
