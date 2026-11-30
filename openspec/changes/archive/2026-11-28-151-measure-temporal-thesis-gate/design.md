# Design

## Context

This is the temporal thesis gate. On 2026-11-27 the maintainer asked for a **truncated** version:
change 150.0's campaign already measured most of the proposal's cells on AWS, against native in the
same sessions. Change 149's gate measured the temporal adjacency on and off, and change 150's gate
measured the time-respecting rewrite. This change runs nothing new. It assembles those numbers into
the per-class report, the ablation and the proposed outcome.

## Decisions

### D1. Truncation: what replaces the proposal's run

| Proposal cell | Source used instead | Scope |
|---|---|---|
| full change 103 workload against native, 1 and 4 workers, warm | 150.0 Q3/Q5 (temporal medium classes A and B; large class A) | AWS c7i.4xlarge, same-session native, 1/4/8 workers |
| class C (time-respecting paths) | 150.0 Q8 (before change 150) and change 150's gate (after) | AWS c7i.4xlarge, temporal medium, 1 worker |
| cold runs | 150.0 Q1 (temporal medium cold processes) | AWS |
| change 47 regression queries as control | 150.0 Q3 LDBC SF1 and SF10 | AWS |
| interpreted against generated | 150.0 Q4 | AWS |
| extend-step kernels off/on (135.2) | none: change 135.2's generated kernel was reverted; only the build-time extend predicate kernel exists | — |
| temporal adjacency off/on | change 149's gate (session 2, `T` = 1/32) | AWS |
| path-predicate rewrite off/on | change 150.0 Q8 against change 150's gate | AWS, two sessions, each against same-session native |
| larger scales | 150.0 temporal large class A | AWS |

Not covered:
- Four workers on class C. The search runs on the coordinator, so workers do not change it.
  Change 150's gate has an eight-worker row as a check.
- Ablation cells combining mechanisms in one session.

The rewrite's before and after come from two sessions. The comparison is therefore a ratio of
ratios, each against native in its own session. The rewrite's effect is two to three orders of
magnitude, far outside session drift.

### D2. Attribution rule

A gain goes to the mechanism whose on/off switch changes it, in the session that measured it:
- code generation: eager or adaptive against interpreted (150.0 Q4);
- data structure: temporal adjacency auto against off (149);
- algorithm: the rewrite against enumerate-then-filter (150.0 Q8 against 150).

The per-element extend predicate kernel is build-time code shared by every mode. It is the
interpreted baseline, not a code-generation gain.

## Report

Ratios are Ladybug4j over native time; below 1 means Ladybug4j is faster. All numbers are AWS
c7i.4xlarge, warm, with geometric means over query sets.

### Class A: window and arithmetic predicates (temporal medium, 30 queries incl. a11–a15)

| | 1 worker | 4 workers | 8 workers |
|---|---|---|---|
| interpreted | 0.41 | 0.46 | 0.48 |
| eager | 0.32 | 0.38 | 0.40 |

- Temporal large, eager: a01, a07, a15 0.34–0.38 (1 worker), 0.45–0.48 (8 workers). The very
  sparse filters a12–a14 are at parity, 0.91–1.07.
- **Code generation:** eager / interpreted 0.78 (1 worker), 0.84 (4 and 8 workers).
- **Temporal adjacency** (149, auto / off): a01 0.78–0.84, a07 0.80–0.84, others 0.99–1.02. The
  narrow-window queries gain about 20 %.
- **Algorithm:** none in class A.
- **Cold:** temporal medium first execution 8.7× native (4.5 s against 0.5 s); 4.0 s with the JDK
  AOT cache. Break-even within 200 executions for 19 of 30 queries (adaptive), at a median of
  about 12 executions.

### Class B: multi-edge predicates (temporal medium, 4 queries)

| | 1 worker | 4 workers | 8 workers |
|---|---|---|---|
| interpreted | 1.48 | 1.55 | 1.26 |
| eager | 1.09 | 1.13 | 0.91 |

- b01 (relay pair) adaptive 0.94–0.98; b02 (fan-in window) 2.03 at 1 worker. b02 is change 159's
  baseline.
- **Code generation:** eager / interpreted 0.72–0.74.

### Class C: time-respecting paths (temporal medium, 1 worker)

| Form | Before 150 (150.0 Q8) | After 150 (150 gate) |
|---|---|---|
| plain enumeration, the controls, lengths 2–4 | 0.20–0.29 | about the same: c01_ctl 11.0 s against the predicate form's 10.6 s |
| `all(...)` exists and count, length 2 | ≥ 6.6 (Ladybug4j timeout at 600 s) | 0.111 (10.5 s against 95 s) |
| the same, lengths 3 and 4 | both engines time out | < 0.018 (10.6–11.0 s; native > 600 s) |
| endpoint forms (`a.id < 1000`), lengths 2–4 | 10.1–21.4 | 0.024–0.079 (21–23 ms against 265–990 ms) |

- **Algorithm (150's rewrite):** before / after is at least 54× on the length-2 `all(...)` forms
  and 230–420× on the endpoint forms.
- **Code generation:** eager / interpreted 0.98–1.01, adaptive the same. None of the gain is
  generated code.
- **Data structure:** none. Change 150 does not read the 149 adjacency (its D7).
- **Workers:** eight workers 1.00–1.04 against one, except c09 at 1.8. The search runs on the
  coordinator.
- **Equal results:** every checksum equals native's where native finished, in every mode.

### Control: LDBC (change 47 set)

LDBC SF1, interpreted: 1.55 (1 worker), 1.00 (4), 0.86 (8), 0.67 (16). SF10: 1.34, 1.10, 0.96.
Code generation 0.99–1.02. The control is not a temporal claim. It shows the temporal results do
not rest on a machine where Ladybug4j is generally faster.

## Proposed outcome (awaiting the maintainer's acceptance)

1. **Advantage claimed** on temporal graphs at temporal medium and large, on AWS c7i.4xlarge,
   warm:
   - **Class A** (window and arithmetic predicates over edges): 0.32–0.48 of native time. Code
     generation earns 16–22 % of that (eager / interpreted 0.78–0.84), and the temporal adjacency
     about 20 % on narrow windows. The rest is the interpreted extend with its build-time predicate
     kernel. Very sparse filters (0.1 % and below) are at parity, not faster.
   - **Class C** (time-respecting paths): 0.02–0.11 of native time, and orders of magnitude where
     native times out. The whole gain is the algorithm of change 150.
2. **Not claimed:**
   - **Class B** (multi-edge predicates): eager 0.91–1.13. b02 at about 2.0 is slower and belongs
     to change 159.
   - **Cold start:** 8.7× native on temporal medium.
3. **Mechanisms kept:**
   - code generation (fused stages, adaptive), on predicate-heavy temporal regions only; on LDBC,
     LSQB and fan-out it is neutral (0.97–1.02);
   - the temporal adjacency (`AUTO`, `T` = 1/32);
   - the time-respecting rewrite.
4. **Narrowed or follow-up:**
   - the generated extend-step kernel stays reverted (change 135.2) and is not claimed;
   - change 150.1: multi-source search, dominance, the ordered-adjacency step and the generated
     step kernel, each with its own gate;
   - cold start: 150.0 follow-up 5 (the JDK AOT cache).
5. **H1–H3 against native:** H3 confirmed at medium (native cost follows enumerated paths: 95 s
   at length 2, over 600 s at 3 and 4). H1 is consistent with class A's ratios on full edge
   scans; at very sparse filters native is at parity.

## Risks / Trade-offs

- Class A and B single-query cells are mostly labelled noisy by the kit's per-cell rule (150.0
  Results). The claims rest on geometric means over sets.
- Class C has no native time for lengths 3 and 4: native times out at 600 s. Those ratios are
  upper bounds.
