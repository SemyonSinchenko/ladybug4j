# Tasks

## 1. Kit

- [x] 1.1 `rebaseline.py`: profiles `rebaseline-a`, `-b`, `-c` (design D1) on `checkpoint4.py`, every timing cell with `MEASURE`; typed subset selected at run time; offline profile check passes.
- [x] 1.2 Profiled phase (design D3) and fork-state and string-kernel phases (design D4).
- [x] 1.3 Report: flag ratios from cells with windows other than `MEASURE` (spec delta); cross-session comparison with change 135's session.
- [x] 1.4 `remote.sh` entries; offline profile check (`rebaseline.py check`) and a local dry run of each profile.

## 2. Session

- [x] 2.1 Run the three profiles on AWS (start each host when its profile is queued, stop it after its DONE marker and no Java process left).
- [x] 2.2 Fetch results; re-run with a second fork any typed ratio that moved more than 1.5x from change 135 (design Risks) (not re-run: every such move is a `group` or `extend` query, explained by changes 135.1-135.3; design Results).

## 3. Findings

- [x] 3.1 Report tables (design D2) and profile shares (design D3) into design.md.
- [x] 3.2 Fork-state and string-kernel results (design D4); proposed follow-ups where D4's rules call for them.
- [x] 3.3 Scope recommendation for change 136 (design D5); the maintainer decides; 136's proposal updated with the outcome.

## 4. Finish

- [x] 4.1 Run `checkFormat`, `check`, `git diff --check`; regenerate `support-matrix.json` and `build-manifest.json`; archive with the delta synced.
