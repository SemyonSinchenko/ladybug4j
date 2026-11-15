# Design

## Decisions

### D1. Same query, both modes, same windows

Every eager-interpreted comparison uses identical windows and two forks per one-worker cell
(change 124.15 H3), with the per-fork JIT facts.

### D2. Default mode decision

The default stays interpreted unless adaptive wins the geomean at 1 and 4 workers on LDBC SF0.1
and SF1 and on typed `small` core by at least 5 % with no query beyond the noise rule; the numbers
and the decision are recorded here.

### D3. Gate (at most 60 minutes)

Accept the fixes when eager / interpreted improves on typed `medium` core and LDBC SF0.1 at 4
workers, and no interpreted query slows.
