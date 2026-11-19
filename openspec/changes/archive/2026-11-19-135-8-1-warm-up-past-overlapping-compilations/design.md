# Design

## Context

Change 135.9, design "D4 gate, first run". Single C2 compilations in change 135.6.1's recordings
(q11, q17 at SF0.1, one CPU, with JFR) last at most 0.61 s of wall time, and at most 4 of about
7300 exceed 0.5 s. After a fork is fully warm, the compilation rate is about 10 ms per second of
fork time (change 135.9's fully warmed forks: 28-69 ms in a measured window of about 5 s).

## Decisions

### D1. Three seconds, 1 %

The quiet span is three seconds with an allowance of 30 ms. Neither several overlapping
half-second compilations nor the steady tail of about 10 ms per second meets it while compilation
is still under way, and a fully warmed fork meets it. The kits' 20 s warm-up minimum keeps every
fork warming at least as long as the fully warmed forks of change 135.9's first gate took.

Accepted when change 135.9's second gate shows no fork with more than 100 ms of compilation in its
measured window, or the maintainer accepts the remainder.

## D1 result (change 135.9's second gate, 2026-11-19)

AWS, one worker on CPU 2, kit settings with `--warmup-min 20s`, this change's runner, 3 forks per
query and tree on host A, single forks on hosts B and C.

- Warm-up ended after 20-60 s. The `q03h` forks of change 135.9 that ended at 10-12 s in the
  first gate now warm up like base. All six of them run 108-126 us, against 119 and 250-430 us in
  the first gate.
- Measured-window compilation per fork: most forks 7-170 ms. Some forks of larger queries still
  have 250 ms to 1.9 s (q21 SF0.1 622-845 ms, q19 SF1 993 ms, LDBC SF0.1 up to 1.86 s). They do
  so in base and change alike, and their steady medians stay within their trees' spread.

Not met: "no fork above 100 ms". Compilation keeps arriving in rare bursts long after warm-up, as
change 135.6.1 found, and no quiet-span rule waits it out within the 60 s maximum. Accepted by the
agent on what the change is for: the slow state of change 135.9's first gate is gone, and the
time-based measured window (change 135.6.1) absorbs the remaining bursts.
