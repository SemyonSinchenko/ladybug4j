# Design: Join on equalities with carried values

## Context

ic7 (SNB SF0.1, `personId` 910): `WITH liker, person, likeTime, min(message.id) AS
latestMessageId MATCH (latestMsg:Post:Comment {id: latestMessageId})`. The new match shares no
node with the plan before it, so `planRegularMatch` plans a cross product (543 outer rows x
324,221 messages) and pulls the equality above it. `FilterPushDownOptimizer` converts such an
equality into a value-keyed `INNER` hash join only when both operands are properties; the
aggregate `latestMessageId` is not one. Native's `visitCrossProductReplace` takes any expression
in scope on its side.

## Decisions

### A key is a property or a value already in scope

`valueCondition` accepts, per side, a property that side evaluates or any expression in that
side's scope (`Schema.inScope`): a column some operator below already computed, which the join
only reads. Neither raises an error, so the error order of the conjuncts left above the join is
unchanged (the reason the conversion was limited to properties). Expressions that are neither,
such as `a.id * 10` across two patterns, stay filters: evaluating them as join keys would move
their evaluation (and errors) below the other conjuncts. The scalar key-type list is unchanged.

### One build factorization group per join

The first version (all conditions joined) turned bi8's `tagId` join plus the filter
`person.id = personId` into a two-key join whose build side is `tag x person` in two unflat
groups. Building it flattened 26M rows on one worker: bi8 27 ms to 1,042 ms. A hash join's build
keys in several groups force the build to flatten their product. Conditions now join only while
their build key lies in the first condition's build group; the others stay filters above the
join, where they select within the unflat group. This also applies to two property conditions,
which had the same cost before this change.

## Measurements

Laptop, warm, 16 workers, `time.py` (4 rounds of 3 passes over 5 bindings, minimum), HEAD
(73fa78d2) against this tree (416-420 included), two interleaved passes each, same session.

| query | HEAD ms | tree ms | native (AWS) ms |
|---|---|---|---|
| ic7 | 778-793 | 76-79 | 36.5 |
| ic14 | 127-137 | 45-46 | |
| bi4 | 697-736 | 662-669 | |
| bi8 | 27.5 | 27.7-28.0 | |

Identical rows. Plan changes at SF0.1 from this change: ic7, ic14, bi4, bi8 (FinBench and LSQB
none).

Scope: one laptop, SF0.1, warm; not an AWS gate. Re-open if a carried key joins a build side whose
key group is large and unselective while the filter form was cheaper (the join builds the cross
product's build side either way).
