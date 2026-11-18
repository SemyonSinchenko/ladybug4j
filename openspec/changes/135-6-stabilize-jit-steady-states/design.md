# Design

## Context

Change 135, session report item 2; recordings `hyp-bimodal` (8 forks with JIT recordings and
compilation logs per fork) and `hyp-noosr`.

## Decisions

### D1. Attribution with OSR off

Eight forks per query with OSR off and compilation logs; for the remaining slow forks, the methods
whose tier history or compiled size differs from the fast forks.

### D2. Restructuring rule

A loop that runs per row or per entry lives in a method small enough that C2 compiles it as a
normal (non-OSR) method after the first batches; slow paths (growth, errors, rare layouts) live in
separate methods not inlined into the loop. One definition per operation still holds; no behaviour
changes.

### D3. Gate

Eight forks per query (q11, q12, q17, q19, plus LDBC SF0.1 and SF1 one-worker cells) on AWS, HEAD
against the change in the same session. Accepted when the slowest-to-fastest fork spread of each
target query falls below 1.3 or the maintainer accepts the measured remainder.
