# Proposal: Prune columns through WITH *

Status: draft stub, from the phrasing probe of draft 500 (2026-12-31). Not implemented; unplaced.

## Why

`WITH *` before `RETURN` changes 56 of 60 corpus plans: every property in scope is scanned and
carried as hash-join payload and projection (LDBC q01 adds `pl.name`, `t.name` to its builds) even
when nothing later reads it. The probe saw no time difference on these small queries; wide string
properties at larger scales would pay in scan and copy bytes.

## What Changes (candidate)

Treat `WITH *` as projecting only the variables and properties a later clause reads, as an
explicit `WITH a, b` does, so projection pushdown removes the rest.
