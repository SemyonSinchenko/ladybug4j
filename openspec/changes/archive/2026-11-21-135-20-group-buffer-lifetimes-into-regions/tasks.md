# Tasks

## 1. Measure

- [x] 1.1 Count arena opens and closes per execution by reason and owner kind at HEAD (LDBC SF0.1 and SF1, q03, q09, q19, q20 and the 30-query set; 1 and 4 workers); record in design.md with the regions they imply.
- [x] 1.2 Weigh confined and epoch arenas against the data; decide the region set; propose the AGENTS.md "Owners and leases" wording for the maintainer.

## 2. Regions

- [x] 2.1 Region scopes for statements and client-result streams; owners and leases as logical authorities over region slices.
- [x] 2.2 Per-buffer scopes only by the counted rules (size, growth, spill, limit fallback, retention cap).
- [x] 2.3 Release paths: client batch release marks its slice; region close returns the bytes; thread-safe and non-blocking; never calls into Python.

## 3. Tests

- [x] 3.1 Lifetime tests for every region kind: close orders, saved segments after region close, cancellation, leak reports, retention cap.
- [x] 3.2 Arrow bridge stress tests (release order, foreign threads, GC-driven release, exit with live arrays, cancellation) green unchanged.
- [x] 3.3 Arena-close bound per execution independent of scale, including client results.

## 4. Gate and finish

- [x] 4.1 AWS gate per the proposal; record in design.md.
- [x] 4.2 Spec deltas; `checkFormat`, `check`, `git diff --check`; regenerate `support-matrix.json` and `build-manifest.json`; archive.
