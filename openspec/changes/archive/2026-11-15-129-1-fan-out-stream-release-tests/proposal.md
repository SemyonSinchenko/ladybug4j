# Proposal

Depends on: 128-count-workers-from-source-work (the worker rule that made these tests single-batch).

## Why

Five Python bridge tests have failed at HEAD since change 124.13. Changes 125-129 recorded them
as pre-existing failures:
- `test_graph_values.py::test_cancelling_a_value_stream_mid_stream_keeps_its_read_arrays`;
- the four cases of `test_timestamps.py::test_arrays_and_stream_released_in_either_order`.

Each test asserts that its result streams in several batches, because it checks release order
and mid-stream cancellation with some arrays exported and others not. The results have 2500 and
6000 rows. A root pipeline's result collector publishes batches of up to 16,384 rows per worker
(`ResultCollector.RESULT_BATCH_ROWS`), so these results came in several batches only while
several workers produced them. Since change 124.13, and with change 128's rows-per-worker rule
(W = 16,384), a source this small runs one worker, so each result is one batch. The engine is
right. The tests' setup no longer gives them the stream they check.

## What Changes

- **The tests keep their premise:** they open their fixture through the test-support path that
  `_blocking.py` already uses, a package `Database` over a Java database with chosen execution
  options. These tests use four threads and one row per worker, so the small sources fan out to
  every worker again, and the stream has several batches.
- Each test's queries, values and checks are unchanged. The test still asserts several batches,
  and a fixture that streamed one batch would fail it again.

## Non-goals

- No engine change; the result batch size and the worker rule stay as measured.

## Capabilities

### New Capabilities

None.

### Modified Capabilities

- `python/embedding`: the stream release tests run on a several-worker stream.

## Impact

- `python/tests` only.
