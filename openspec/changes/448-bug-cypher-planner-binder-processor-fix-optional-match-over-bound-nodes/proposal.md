# Proposal: Fix OPTIONAL MATCH over bound nodes

Status: draft stub, from the audit of upstream LadybugDB issues against ladybug4j (2026-12-30). Toy repros were run on a database built by native v0.22.1 and read by ladybug4j; not implemented; unplaced.

## Why

OPTIONAL MATCH planning is wrong or fails when the optional pattern starts at, relabels or consists
of nodes bound earlier. Toy graphs are small (A/B node tables, E and R rel tables).

| upstream | query shape | expected | ladybug4j |
|---|---|---|---|
| #1755 | `MATCH (a:A {id: 4}) OPTIONAL MATCH (a)-[:E]->(b) WHERE b.flag = 1 OR a.val = b.val` with `a.val` NULL, `b.flag` 1 | (4, 2) | (4, NULL); native the same |
| #1966 | `MATCH (a) OPTIONAL MATCH (a:A) RETURN label(a), count(*)` over A (4) and B (3) | A 4, B 3 | A 4 (B rows dropped) |
| #1970 | `MATCH (b:A), (x:A) OPTIONAL MATCH (b)-[:E]->(c:A), (x)-[:R]->(d:B) RETURN count(*)` | 19 | PlannerInvariantException "already in scope" |
| #1965 | `MATCH (a:A) WITH a OPTIONAL MATCH (a), (b:B) WHERE b.val = a.val` | one row per a | IndexOutOfBoundsException -1 (also `EXISTS { MATCH (a), (c:B) ... }`) |
| #1547, #1958 | `MATCH (a {id: 3}) OPTIONAL MATCH p = (a) WHERE a.id > 100 RETURN p IS NULL, length(p)` | true, NULL | false, 0 |
| #1363, #1367 | `K(FROM P TO P)`; `MATCH (o:O) OPTIONAL MATCH (o)-[:K]->(x:P)` (also `COUNT{}`, `EXISTS{}`) | NULL / 0 / false per o | error "no relationship table of connects the bound and neighbor tables" (`PhysicalMapper.rejectExtend`, empty rel name in the message) |
| #1945, #1142 | `MATCH (a:A) OPTIONAL MATCH (a) WHERE a.id = k` and a correlated `OPTIONAL MATCH (t:Tag {id: aid})` | optional filter / lookup | unsupported "optional match primary-key lookup" |

## What Changes (candidate)

1. A predicate of an OPTIONAL MATCH that mixes outer and optional variables stays a filter of the
   optional side above the join; never a join key or a pushed conjunct (#1755).
2. A label on an already bound node, a bare bound node as a pattern part, and a single-node named
   path in OPTIONAL MATCH plan as an optional filter of the bound row: the row stays, the optional
   part is NULL when the filter fails (#1966, #1965, #1547, #1958).
3. An optional pattern with several parts on different bound nodes plans as one subplan joined on all
   bound node IDs (#1970).
4. An extend with no rel table connecting the bound node's table maps to an empty extend (NULL, 0 or
   false on the optional or subquery side) instead of an error (#1363/#1367).
5. OPTIONAL MATCH of a bound or correlated node with a primary-key predicate plans as an optional
   filter or lookup (#1945, #1142).

## Scope

binder and planner (optional-join planning), processor `PhysicalMapper`. Unit tests over in-memory sources with the queries above.
