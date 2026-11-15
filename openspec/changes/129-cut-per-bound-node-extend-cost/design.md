# Design

## Context

Change 124.12 design D4 (why the bound group is flat, which operators read packed slices) and its
decision; change 124.15 typed and fan-out results.

## Decisions

### D1. Attribute before choosing

Per operator above the extend: ns per bound node at degree 1 and 1024, at 1 worker, against
native `PROFILE`'s per-operator times on the same query; the model choice cites this table.

### D2. Model choice

A unless the per-operator table shows that the one-row protocol cannot come within 2x of native per
bound node; B needs the maintainer's approval of its scope before implementation, because it
changes the execution model of every generic operator.

### D3. Accept

ns per bound node at 1 worker at most half of the previous tree's on every fan-out kind, typed
`extend` shapes at least 2x faster, no LDBC query slower beyond the noise rule.
