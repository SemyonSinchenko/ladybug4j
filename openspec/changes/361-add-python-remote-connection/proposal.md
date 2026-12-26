# Proposal

Draft stub from the Arrow Flight request after change 315 (2026-12-26). Unplaced. Depends on draft
359. **Needs a maintainer decision first.** `AGENTS.md` ("Repository boundaries") says the
companion Python package "embeds the JVM in-process (JPype) and receives results only through the
Arrow C Data Interface. It does not use a socket protocol". This change contradicts that rule, so
it can proceed only if the maintainer changes the rule.

## Why

With draft 359, any Arrow-native client reaches a server through `adbc_driver_flightsql`. Users of
the `ladybug4j` package would still have to switch to another API to go remote.

## What Changes

- Option A (no package change): a short human document of the ADBC usage. It needs the maintainer's
  explicit request, per the `docs/` rule.
- Option B: `ladybug4j.connect("grpc://host:port", user=..., password=...)` returns a remote
  connection with the same public query API (`execute`, parameters, `get_as_arrow`), backed by
  `adbc_driver_flightsql`.
  - The dependency is optional, `ladybug4j[remote]`, pinned in the lockfile.
  - No JVM starts for a remote connection.
  - The TUI can open a remote connection through the same public API.
  - Tests run against a server started by the test.
- Whichever option is chosen, the `python/` boundary rule is reworded in the same change.

## Impact

`python`, `AGENTS.md` (maintainer edit), the python spec.
