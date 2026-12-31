# Proposal: Fix dataset downloads and the canonical tree sync

Status: draft stub, from change 410 (2026-12-31); not implemented; unplaced.

## Why

Preparing a fresh AWS instance for the change 410 audit hit two defects in the benchmark harness.
Both were worked around by hand on the instance; neither workaround is committed.

1. `datasets.py ldbc --scale 1|10` fails with `HTTP Error 403: Forbidden`. On 2026-12-31,
   `https://datasets.ldbcouncil.org/snb-interactive-v1/...` answered 403 to the user agent
   `Python-urllib/3.12` and 200 to curl's. `download()` in `benchmark/harness/datasets/datasets.py`
   calls `urllib.request.urlopen(url, ...)` without headers. `benchmark/harness/fixtures/build_native.py`
   already sends `User-Agent: ladybug4j`, and `tools/lbug_oracle.py` does not. The workaround was
   to fetch both archives with curl into `.build-cache/datasets/ldbc-snb-sf{1,10}/archive/`, where
   `fetch()` verified them against their pins.
2. `remote.sh <host> <key> sync ladybug4j` turns `~/ladybug4j/.build-cache` into a symlink to
   itself. `sync` runs `ln -sfn ~/ladybug4j/.build-cache ~/$4/.build-cache`, and with `$4` equal
   to the canonical tree that link points at its own path. Every later dataset build then fails
   with `OSError: [Errno 40] Too many levels of symbolic links`.

## What Changes

- Every harness and tool download sends one fixed, generic user agent; one shared helper, if that
  is simpler than three call sites.
- `remote.sh sync` creates `~/ladybug4j/.build-cache` as a directory when the tree is the
  canonical one, and links it only from other trees.

## Impact

`benchmark/harness/datasets/datasets.py`, `tools/lbug_oracle.py`, `benchmark/harness/remote/remote.sh`.
No engine change.
