package io.github.semyonsinchenko.ladybug4j.processor;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * The shared path choice of regions and operator stages: an exploring morsel never changes the
 * preferred path, and only a flush beyond the margin does.
 */
@Timeout(60)
class PathChoiceTest {

  private static final int GENERATED = PathChoice.GENERATED;
  private static final int INTERPRETED = PathChoice.INTERPRETED;

  /** A choice whose averages are the given times per unit. */
  private static PathChoice measured(long interpreted, long generated) {
    PathChoice choice = new PathChoice();
    choice.add(GENERATED, generated, 1);
    choice.add(INTERPRETED, interpreted, 1);
    return choice;
  }

  @ParameterizedTest
  @ValueSource(ints = {1, 8})
  void exactlyEveryThirtySecondMorselRunsTheOtherPath(int workers) throws Exception {
    // Generated 0.95 of interpreted: beyond the margin, so generated is preferred and stays so.
    PathChoice choice = measured(100, 95);
    AtomicLong others = new AtomicLong();
    ExecutorService pool = Executors.newFixedThreadPool(workers);
    try {
      Future<?>[] tasks = new Future<?>[workers];
      for (int w = 0; w < workers; w++) {
        tasks[w] =
            pool.submit(
                () -> {
                  for (int m = 0; m < 320 / workers; m++) {
                    if (choice.next() == INTERPRETED) {
                      others.incrementAndGet();
                    }
                  }
                });
      }
      for (Future<?> task : tasks) {
        task.get(30, TimeUnit.SECONDS);
      }
    } finally {
      pool.shutdownNow();
    }
    assertEquals(320 / PathChoice.EXPLORE_EVERY, others.get());
    assertTrue(choice.preferred(GENERATED));
  }

  @Test
  void anExploringMorselReturnsToThePreferredPathWithinTheMargin() {
    // 2 % apart: inside the margin, so the preference never moves, whichever path a flush adds.
    PathChoice choice = measured(100, 102);
    for (int m = 1; m <= 96; m++) {
      int path = choice.next();
      assertEquals(
          m % PathChoice.EXPLORE_EVERY == 0 ? INTERPRETED : GENERATED, path, "morsel " + m);
      assertFalse(choice.add(path, path == GENERATED ? 102 : 100, 1));
    }
  }

  @Test
  void aFlushBeyondTheMarginMovesThePreferenceForEveryCaller() {
    PathChoice choice = measured(100, 95);
    assertTrue(choice.preferred(GENERATED));
    // The generated path deoptimized: its decaying average passes interpreted's beyond the margin.
    boolean moved = false;
    for (int flush = 0; flush < 20 && !moved; flush++) {
      moved = choice.add(GENERATED, 1_000, 1);
    }
    assertTrue(moved);
    assertTrue(choice.preferred(INTERPRETED));
    assertEquals(INTERPRETED, choice.next());
  }

  @Test
  void aPathWithoutASampleIsTriedFirst() {
    PathChoice choice = new PathChoice();
    assertEquals(GENERATED, choice.next(), "the preferred path has no sample");
    choice.add(GENERATED, 10, 1);
    assertEquals(INTERPRETED, choice.next(), "the other path has no sample");
    choice.add(INTERPRETED, 10, 1);
    assertEquals(GENERATED, choice.next());
    assertTrue(Double.isNaN(new PathChoice().average(INTERPRETED)));
  }
}
