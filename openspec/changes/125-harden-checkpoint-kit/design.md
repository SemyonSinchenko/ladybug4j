# Design

## Decisions

### D1. Process groups

Every step starts its command in a new process group (`start_new_session=True`); a bound, a
timeout or a stop sends SIGTERM to the group, then SIGKILL after a grace period, and the kit
waits until no process of the group remains before it records the step.

### D2. Datasets per profile

Each profile lists the datasets its phases read; the `datasets` phase builds exactly those.

### D3. One option table per cell kind

LDBC, typed, load and series cells take their options from one table; a ratio pairs only cells
of the same kind, and the report flags a pair whose windows differ.
