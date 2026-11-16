# Design

## Decisions

### D1. Instances and hours

Maintainer decision 2026-11-15 (during change 125): three instances, each session within 12 hours
(15 at most), because an 18-hour session risks too much. Profile B of 124.15 needs about 18 hours
at the change 125 estimates (`EXPECTED` in `checkpoint3.py`), so its phases are split over two
instances; A stays as in 124.15 (about 10 hours measured). Each instance carries about 25 minutes
of fixed cost (build, three calibrations, shared cell, repeat). From the 124.15 estimates:

| Profile | Phases (expected minutes) | Total |
|---|---|---|
| `checkpoint4-a` | the 124.15 A phases | about 10 h |
| `checkpoint4-b` (typed) | coverage-b3 45, typed3 310, fanout 25, idle-b 65, typed-large-repeat 30, memory-large 40, recordings-b 41 | about 9.7 h |
| `checkpoint4-c` (graph workloads, codegen) | lsqb-temporal 300 (a lower bound), codegen3 135, micro-jmh 76 | about 8.9 h |

Every ratio stays on one instance: each phase carries its own baselines, and typed-large-repeat
(the noise repeat of typed3) stays on typed3's host. Typed `large` is built on B only. C's drop
order drops lsqb-temporal's 7-worker half first, as its time is uncertain. The interleaved base
trees of D2 add cells; the hours are re-estimated when the profiles are written, and the split
moves phases rather than exceeding 12 hours.

### D2. Families compared within the session

LDBC gaps, typed, fan-out, execution and idle families run base and HEAD interleaved in each
session; the report labels a cross-session ratio context, not fact.

### D3. Session report and decision

As change 124.15: setup, stability, the family tables, hypothesis cells in the remaining time,
the ranked candidates, and the maintainer's decision on the order that follows.

### D4. Absorbed checks (maintainer, 2026-11-16)

Former drafts 146, 148, 149 and 150 were removed and their questions moved here; the session report
answers each, and a follow-up change is drafted only where the answer shows a win:

| Former | Question in this round | Evidence already recorded |
|---|---|---|
| 146 | Modes per query (cold, warm, 1 and 4 workers) on LDBC and the class A queries that run; per-operator attribution and the Amdahl ceiling; change 104 kill criteria; change 107 D9 default-mode rule; continue, re-aim or narrow | Change 134: eager / interpreted LDBC SF0.1 1.04 (t1), 1.05 (t4), typed `small` 0.93; adaptive 1.01 and 0.99; the rule keeps `INTERPRETED` |
| 148 | Each Vector API kernel and SIMD block against a plain scalar loop under C2 (JMH smoke over density, null fraction, ASCII, length, batch size) and end to end; a kernel without a win is listed for removal | `kernel-decisions.md` records |
| 149 | ASCII-eligible string rows per workload; decode time in integer, date and timestamp codecs that encoded-domain comparisons could skip | Change 133: string decode shares |
| 150 | String-predicate share per workload; dictionary repetition of every filtered string column | Change 133 E2 (names 2.6-3x, text unique); change 132 profiles: string predicates 0-0.6 % of nine LDBC queries, 1.9 % of q17 |

The class A queries of change 103 that need change 145's temporal functions are skipped, as their
full end-to-end gate moves to the temporal thesis gate.

