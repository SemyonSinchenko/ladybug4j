package io.github.semyonsinchenko.ladybug4j.processor;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

@Timeout(30)
class PipelineCompletionTest {

  @Test
  void startsUncompletedAndRaisesMonotonically() {
    PipelineCompletion completion = new PipelineCompletion();
    assertEquals(-1, completion.completedThrough());
    assertTrue(completion.completeThrough(2));
    assertFalse(completion.completeThrough(2));
    assertFalse(completion.completeThrough(1));
    assertEquals(2, completion.completedThrough());
    assertTrue(completion.completeThrough(5));
    assertEquals(5, completion.completedThrough());
  }

  @Test
  void concurrentRaisesEndAtTheMaximumAndReportEachNewMaximumOnce() throws Exception {
    int threads = 8;
    int maxIndex = 2_000;
    for (int round = 0; round < 20; round++) {
      PipelineCompletion completion = new PipelineCompletion();
      CountDownLatch start = new CountDownLatch(1);
      ExecutorService pool = Executors.newFixedThreadPool(threads);
      try {
        List<Future<boolean[]>> futures = new ArrayList<>();
        for (int t = 0; t < threads; t++) {
          futures.add(
              pool.submit(
                  () -> {
                    start.await(10, TimeUnit.SECONDS);
                    boolean[] raised = new boolean[maxIndex + 1];
                    for (int index = 0; index <= maxIndex; index++) {
                      raised[index] = completion.completeThrough(index);
                    }
                    return raised;
                  }));
        }
        start.countDown();
        int[] successes = new int[maxIndex + 1];
        for (Future<boolean[]> future : futures) {
          boolean[] raised = future.get(10, TimeUnit.SECONDS);
          for (int index = 0; index <= maxIndex; index++) {
            if (raised[index]) {
              successes[index]++;
            }
          }
        }
        assertEquals(maxIndex, completion.completedThrough());
        // Each index is raised to by at most one thread, and the maximum by exactly one.
        int total = 0;
        for (int index = 0; index <= maxIndex; index++) {
          assertTrue(successes[index] <= 1, "index " + index + " raised twice");
          total += successes[index];
        }
        assertEquals(1, successes[maxIndex]);
        assertTrue(total >= 1 && total <= maxIndex + 1);
      } finally {
        pool.shutdownNow();
        assertTrue(pool.awaitTermination(10, TimeUnit.SECONDS));
      }
    }
  }
}
