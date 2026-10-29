# Completion findings (design D7)

Resolution: the maintainer accepted option 1. Design D7 now specifies the ATN walk.

The original design D7 computed completions from `parser.getExpectedTokens()` at the first error
of the text before the cursor word. This report is the coarseness record that it asked for. It
shows that the mechanism cannot satisfy the `Completions` scenarios of the spec delta.

## Observation

A first `parser/.../CompletionScanner.java`, since replaced, implemented the original D7: the
text before the word is lexed, a sentinel token outside the vocabulary is appended, and the plain
generated parser runs with an error strategy that records the expected tokens and rule context of the first error. Results:

| Text before the cursor word | Keywords reported | Identifier position |
|---|---|---|
| `` (empty) | statement starters (`MATCH`, `RETURN`, `CREATE`, ...) | none |
| `MATCH (n) ` | clause starters (`MATCH`, `RETURN`, `WITH`, `UNWIND`, ...) | none |
| `MATCH (n:` | the same clause starters | **none** |
| `MATCH (n)-[r:` | the same clause starters | **none** |
| `MATCH (n) WHERE n.` | the same clause starters | **none** |
| `MATCH (n {` | the same clause starters | **none** |
| `MATCH (n) RETURN ` | `DISTINCT` | **none** |
| `MATCH (n) RETURN n ` | none | none |

The cause is ANTLR's ALL(*) prediction. The clause loop of `oC_SinglePartQuery` is one decision
whose lookahead runs through the whole `MATCH` clause up to the sentinel. The decision fails there
and reports `NoViableAlt` at its own state, which is before `MATCH`. So
`getExpectedTokens()` describes the start of the clause, not the cursor. The parser never enters
`oC_NodeLabels`, so the label scenario (`MATCH (n:Per` → `Person`@9) cannot pass. `MATCH (n) RET`
→ `RETURN`@10 passes only because `RETURN` happens to start a clause. `WHERE`, the correct
continuation at that position, is missing.

## Probe of an alternative (not committed)

A throwaway probe inserted each keyword token, and one identifier token, before the sentinel. It
then accepted the candidate when the parser's first error came after it:

| Text | Accepted keywords (excerpt) | Time, all candidates |
|---|---|---|
| `MATCH (n) ` | `WHERE`, `HINT`, `RETURN`, `MATCH`, `WITH`, ... | 2–8 ms |
| `MATCH (n) RETURN n ` | `AS`, `ORDER`, `LIMIT`, `AND`, `OR`, ... | ~24 ms |
| `MATCH (n:` | identifier accepted | ~5 ms |

The keyword sets are exact. The identifier kind (label, relationship type, or property) is still
not recoverable, because prediction fails at the outer decision before the identifier token is
consumed, so no rule context exists for it.

## Options for the maintainer

1. **ATN walk in `:parser` (recommended).** Simulate the parser ATN from the start rule over the
   prefix tokens, keeping (state, rule-stack) configurations, in the style of antlr4-c3 but with no
   new dependency. At the end, the reachable token transitions are the expected tokens at the
   cursor. The rule stacks containing `oC_NodeLabels`, `oC_RelationshipTypes`, or
   `oC_PropertyLookup`/`oC_PropertyKeyName` give the identifier kind from the grammar, not from
   string heuristics. Precedence predicates of left-recursive rules are taken as true, which can
   only over-approximate. This needs a D7 rewrite in the design.
2. **Candidate insertion with the generated parser.** The keywords are exact, but the identifier
   kind is not, so the label and relationship scenarios still fail. It would need a
   preceding-token heuristic, which D7 rejects.
3. **Keep D7 and amend the spec.** Drop or weaken the `MATCH (n:Per` scenario. This is not
   recommended, because label completion is the main TUI use.
