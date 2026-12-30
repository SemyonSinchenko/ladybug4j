# Proposal: Make list predicates three-valued and fix string indexing and regex escapes

Status: draft stub, from the audit of upstream LadybugDB issues against ladybug4j (2026-12-30). Toy repros were run on a database built by native v0.22.1 and read by ladybug4j; not implemented; unplaced.

## Why

Expression semantics, mostly copied from native:

| upstream | query | expected | ladybug4j |
|---|---|---|---|
| #1816, #1217 | `0 IN [1, NULL]`; `0 IN [NULL]`; `'' IN ['a', NULL]`; `false IN [true, NULL]` | NULL | false (native the same) |
| #1769 | `none(x IN [NULL, 0] WHERE x = 1)` | NULL | true (check `all` and `single` too; `any` is right) |
| #1444 | `size('\r\nab')` vs `size('\r\nab成')`; `substring`, `left`, `right`, `reverse` | one rule | CR LF is one or two characters depending on non-ASCII bytes (native the same) |
| #1441 | `'hello'[-9]`, `array_extract('hello', 9)`, `'成績'[3]` | '' | 'h', 'o', '績' (clamped) |
| #1248 | `regexp_replace('a\\b', '\\\\', 'X')` with a literal pattern vs a row pattern; `'a\\b' =~ 'a\\\\b'` | `aXb` both; true | literal path unescapes twice (`a\b`, false); row path once. `FunctionContracts.REGEX_FUNCTIONS` copies native's rule on purpose |

## What Changes (candidate)

1. IN and LIST_CONTAINS return NULL when nothing matches and an element or the probe is NULL;
   NONE/ALL/SINGLE are three-valued (#1816, #1217, #1769). Interpreted and generated kernels agree.
2. One character unit for size/substring/left/right/reverse, without the ASCII shortcut (#1444);
   string extraction bounds-checks against the character count, no clamping (#1441).
3. Maintainer decision (2026-12-30): fix #1248 — one unescape rule for literal, parameter and row
   regex patterns; drop the copied second unescape.
4. Record each deviation from native in `fixtures/native-v49/provenance/upstream-defects.md` and the
   functions spec.

## Scope

function kernels (list, string, regex) and their generated forms; functions spec deltas.
