# Tasks

## 1. Fix

- [ ] 1.1 In `QueryBinder.bindSingleQuery`, collect the unique names of the previous part's projection expressions and pass them to `requireNoAggregateToEvaluate`. Use them for match predicates and order keys, and add them to the projected set for the `WITH` predicate. Make `firstAggregate` return null for any expression whose unique name is in the set.
- [ ] 1.2 Add binder tests in the style of `WithBindingTest`: a later `ORDER BY c`; `ORDER BY d` where `d = c + 1` is carried; `WITH … WHERE c > 1` in a second `WITH`; a later match predicate on `c`; and the negative `RETURN a.ID ORDER BY COUNT(*)`, which keeps native's message. Verify that the positive tests fail before the fix.
- [ ] 1.3 Add an end-to-end unit test over an in-memory test source: `WITH k, sum(CASE … END) AS s WHERE s >= x RETURN k, s ORDER BY s DESC, k`, with hand-checked values.

## 2. Verification

- [ ] 2.1 Run `a06_risk_score_case` and `a06_risk_score_case_ctl` on temporal `small`. Verify that rows and checksums equal the committed native captures.
- [ ] 2.2 Run `timeout 600s ./gradlew checkFormat --no-daemon`, `timeout 600s ./gradlew check --no-daemon` and `git diff --check`. Regenerate `support-matrix.json` and `build-manifest.json` and confirm that no entry changed status.

## 3. Archive

- [ ] 3.1 Archive with `/openspec-archive-change`, syncing the delta. The maintainer commits from the host.

## Stale requirements (mandatory)

- [ ] S.1 Before archiving, search all main specs (`openspec/specs/**`), `openspec/README.md` and the Javadoc of the touched classes for requirements or text this change makes stale or contradicts. Update every stale requirement through a MODIFIED or REMOVED delta in this change, and list non-spec hits for the maintainer. Archiving with a known stale requirement left in the main specs is not allowed.
