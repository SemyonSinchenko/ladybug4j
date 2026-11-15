# Tasks

## 1. Decisions

- [x] 1.1 Record the maintainer's answers (instances and hours, pre-build, SF3, extra cells) in design.md, with dates.

## 2. Kit (D2-D5)

- [x] 2.1 Add `checkpoint3-a` and `checkpoint3-b` with the D2 and D3 phases, bounds, expected minutes and drop orders, and the five-tree ladder.
- [x] 2.2 Add the cross-session comparison and the fork-spread table to the report; extend the offline report self-test with a previous-session fixture.
- [x] 2.3 Dry-run both profiles on the laptop (correctness only); recalibrate the expected minutes from 124.10.

## 3. Gates before the sessions

- [ ] 3.1 Run `checkFormat`, `check` (on the host if the container cannot finish it) and `git diff --check`; make the tree tarballs.

## 4. Sessions

- [x] 4.1 Pre-build missing datasets in an attended run; start both profiles; fetch the results into `.agents-memory/124-15/`; confirm the idle states were restored.
- [x] 4.2 Run the report with `--previous` pointing at the 124.10 results; write design.md "Session report".

## 5. Decision and archive

- [x] 5.1 Present the report and record the maintainer's decision in design.md.
- [x] 5.2 Regenerate `support-matrix.json` and `build-manifest.json`; archive with the delta synced. The maintainer commits from the host.
