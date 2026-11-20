# Proposal

Depends on: 135-19-budget-hot-method-size (its predecessor in the order); 124-8-scope-execution-memory-to-one-arena
(the execution region); 135-4, 135-5 and 135-9 (archived: region growth threshold, grouped result buffers,
statement-retained chunks). Added by the maintainer on 2026-11-20.

## Why

The memory model fixes physical lifetime per buffer: "Every native buffer SHALL have exactly one memory owner"
(vector-memory:68), each owner has its own segment scope (vector-memory:209 "Owner-level segment lifetime"),
and AGENTS.md "Owners and leases" describes the same. On JDK 25 a segment scope is an `Arena.ofShared()`, and
closing one is a handshake with every JVM thread:
- about 7.3 us per open and close (change 104.3), 7.0 us with 1 parked thread, 12.7 us with 17, 3.3 ms when
  the CPUs are oversubscribed (change 124.8);
- 32-71 % of short LDBC queries at the time (change 124.10);
- in the fourth checkpoint, q03 grew from 55 to 384 us from SF0.1 to SF1 while native stayed flat, mostly
  `VM_HandshakeAllThreads` reached from export release (change 135, item 3).

Five changes patched around the rule: owners grouped (104.5), one arena per execution (124.8), small grown
buffers kept in the region (135.4), result buffers grouped (135.5), statement-retained chunks (135.9, whose
first gate regressed q09 1.78x when allocation under the statement governor fell back to one arena per
owner). Client results are still excluded from regions and keep one arena each (vector-memory:687 "Region
exclusions and cap"); point lookups are still 3x native at SF0.1 and 5x at SF1 (change 135.10). The rule
also assumes a zero balance per execution, which blocked retained operator state (changes 104.2, 131.1,
deferred 206).

## What Changes

- **The physical lifetime unit becomes a region, not a buffer.** Lifetimes: execution, prepared statement,
  client-result stream, and the database pools (page cache, derived structures). Each region has one shared
  segment scope, opened and closed a bounded number of times per region (and per morsel, as
  vector-memory:710 already bounds executions).
- **Owners and leases stay, as logical authorities** over region slices: idempotent close, deterministic
  failure after close, accounting by pool, leak reports. They no longer carry a segment scope.
- **A buffer gets a scope of its own only by rule:** at or above a size threshold, a grown buffer at or above
  the growth threshold, spillable state, and the fallback when a region chunk does not fit the limit; every
  such scope is counted by reason (as today's region exclusions).
- **Client results:** a result stream's batches share the stream's region; a batch released by the client
  marks its slice closed, and the region's bytes return when the stream and every batch are closed, under a
  retention cap with a counted fallback. The Arrow release callback stays the only way a client gives up a
  batch, and release stays thread-safe and non-blocking (AGENTS.md FFI discipline).
- **Statement region:** the change 135.9 retained state and the deferred change 206 state live in it; the
  zero-balance-per-execution assumption becomes "zero balance per region at its close".
- **Measurement first (task 1):** arena opens and closes per execution by reason and owner kind at HEAD, on
  LDBC SF0.1 and SF1 (q03, q09, q19, q20 and the 30-query set), so the design picks the regions from data.
  Alternatives the design weighs against the data: confined arenas for buffers one thread owns end to end,
  and epoch arenas (owners of one epoch share a scope that closes when the epoch's last member closes).
- **Rules to rewrite:** vector-memory "One owner and retainable lease model", "Owner-level segment
  lifetime", "Execution region lifetime mode", "Query execution uses a region by default", "Region exclusions
  and cap", "Shared-arena closes per execution bounded by plan and morsels" (extended to client results and
  statements); memory-manager "Client results hold the CLIENT_RESULTS pool" and "Statement-retained chunks
  hold the DERIVED pool"; architecture/ladybug-contracts "State ownership classification". AGENTS.md "Owners
  and leases" is maintainer text: the design proposes its new wording.

## Gate

AWS, one session, native in the same session (change 135.10 kit): LDBC SF0.1 and SF1 at 1 and 4 workers,
the point lookups q03 and q09 at both scales, and typed `medium` core as a control. Required: shared-arena
closes per execution bounded by the plan and independent of scale for every lifetime, including client
results; q03 and q09 per-execution time flat in scale within the noise rule; no query slower beyond the
noise rule; memory high-water within the configured budgets. The leak, release-order, foreign-thread, GC and
exit-with-live-arrays stress tests of the Arrow bridge pass unchanged.

## Non-goals

Changing the allocator (Arrow stays the allocator of record, AGENTS.md "Arrow, FFM, and mapped storage");
spilling (changes 137-140); operator-state retention beyond what change 135.9 has (deferred 206 may follow).

## Capabilities

### Modified Capabilities
- `common/vector-memory`, `common/memory-manager`, `main/arrow-export`, `main/client-session`,
  `architecture/ladybug-contracts`.

## Impact

`common` (memory owners, governors, regions), `processor` (execution and statement state), `main` (results,
export, Python bridge release path); the bridge stress tests; AGENTS.md wording (maintainer).
