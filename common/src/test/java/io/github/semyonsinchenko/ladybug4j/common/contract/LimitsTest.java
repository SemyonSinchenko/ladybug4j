package io.github.semyonsinchenko.ladybug4j.common.contract;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/**
 * Pins the engine limits to the values their former definition sites held ({@code
 * fixtures/native-v49/provenance/contract-format-and-limits-native-facts.md}) and to native where a
 * native fact exists.
 */
class LimitsTest {

  @Test
  void vectorLimits() {
    assertEquals(1 << 11, Limits.DEFAULT_VECTOR_CAPACITY, "native DEFAULT_VECTOR_CAPACITY");
    assertEquals(1_000_000_000, Limits.MAX_VECTOR_CAPACITY);
    assertEquals(64, Limits.MAX_FIXED_BYTE_WIDTH);
    assertEquals(NativeFormat.CHUNKED_NODE_GROUP_CAPACITY, Limits.DEFAULT_VECTOR_CAPACITY);
  }

  @Test
  void memoryLimits() {
    assertEquals(Long.MAX_VALUE, Limits.DEFAULT_QUERY_MEMORY_BYTES, "unlimited, as native");
    assertEquals(1024L * 1024, Limits.WORKER_CREDIT_CHUNK_BYTES);
    assertEquals(
        Math.round(0.8 * 100),
        Limits.DEFAULT_BUFFER_POOL_PERCENT_OF_PHYSICAL,
        "native DEFAULT_PHY_MEM_SIZE_RATIO_FOR_BM");
  }

  @Test
  void durationsArePinnedAndPositive() {
    long[] durations = {
      Limits.QUERY_TIMEOUT_MILLIS,
      Limits.WORKER_STOP_TIMEOUT_MILLIS,
      Limits.CODEGEN_COMPILE_TIMEOUT_MILLIS,
      Limits.STATISTICS_LOCK_WAIT_MILLIS,
      Limits.INDEX_LOAD_WAIT_MILLIS,
      Limits.MEMORY_WAIT_TIMEOUT_MILLIS,
      Limits.TASK_POLL_MILLIS,
    };
    for (long duration : durations) {
      assertTrue(duration > 0, "duration " + duration);
    }
    assertEquals(10 * 60_000L, Limits.QUERY_TIMEOUT_MILLIS);
    assertEquals(30_000L, Limits.WORKER_STOP_TIMEOUT_MILLIS);
    assertEquals(30_000L, Limits.CODEGEN_COMPILE_TIMEOUT_MILLIS);
    assertEquals(2 * 60_000L, Limits.STATISTICS_LOCK_WAIT_MILLIS);
    assertEquals(2 * 60_000L, Limits.INDEX_LOAD_WAIT_MILLIS);
    assertEquals(30_000L, Limits.MEMORY_WAIT_TIMEOUT_MILLIS);
    assertEquals(20L, Limits.TASK_POLL_MILLIS);
  }

  @Test
  void poolSharesAreInRangeAndSumTo100() {
    int[] shares = {
      Limits.PAGE_CACHE_SHARE_PERCENT,
      Limits.EXECUTION_SHARE_PERCENT,
      Limits.CLIENT_RESULTS_SHARE_PERCENT,
      Limits.DERIVED_SHARE_PERCENT,
    };
    int sum = 0;
    for (int share : shares) {
      assertTrue(share >= 1 && share <= 100, "share " + share);
      sum += share;
    }
    assertEquals(100, sum);
  }
}
