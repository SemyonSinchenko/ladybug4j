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
      choice.endMorsel();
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
      choice.endMorsel();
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

  @Test
  void flushesInsideAMorselAddWithoutDecay() {
    PathChoice choice = new PathChoice();
    choice.add(GENERATED, 100, 1);
    choice.add(GENERATED, 300, 1);
    assertEquals(200.0, choice.average(GENERATED), 1e-9);
    choice.endMorsel();
    assertEquals(200.0, choice.average(GENERATED), 1e-9, "a morsel end keeps the average");
    choice.add(GENERATED, 0, 1);
    assertEquals(
        400 * PathChoice.DECAY / (2 * PathChoice.DECAY + 1), choice.average(GENERATED), 1e-9);
  }

  @Test
  void aMorselEndDecaysThePathThatRanNoSample() {
    // Interpreted ran only in the first morsel; generated in the next three. Both histories fade
    // per morsel of the statement, so interpreted's next sample counts as after three morsels.
    PathChoice choice = new PathChoice();
    choice.add(INTERPRETED, 100, 1);
    choice.endMorsel();
    for (int morsel = 0; morsel < 3; morsel++) {
      choice.add(GENERATED, 50, 1);
      choice.endMorsel();
    }
    choice.add(INTERPRETED, 0, 1);
    double weight = Math.pow(PathChoice.DECAY, 4);
    assertEquals(100 * weight / (weight + 1), choice.average(INTERPRETED), 1e-9);
  }

  @Test
  void coldSamplesBeforeTheStageExistedDoNotOutweighLaterExplores() {
    // LSQB q2's build: a first morsel of cold interpreted samples (735 per unit, 16,384 units),
    // then generated morsels at 330 per unit whose last flush is often empty (a morsel of exactly
    // 128 periodic flushes), and every 32nd morsel an interpreted explore at 250 per unit.
    PathChoice choice = new PathChoice();
    choice.add(INTERPRETED, 735L * 16_384, 16_384);
    choice.endMorsel();
    boolean switched = false;
    for (int morsel = 1; morsel <= 64 && !switched; morsel++) {
      int path = choice.next();
      long cost = path == GENERATED ? 330 : 250;
      for (int flush = 0; flush < 128; flush++) {
        switched |= choice.add(path, cost * 64, 64) && choice.preferred(INTERPRETED);
      }
      choice.endMorsel();
    }
    assertTrue(switched, "the first explore after the cold start moves the preference");
    assertTrue(choice.preferred(INTERPRETED));
  }

  @Test
  void oneCheapMorselOfManyFlushesDoesNotOutweighEarlierMorsels() {
    // Interpreted 90 per unit, generated 100 over ten morsels of a hundred flushes each:
    // interpreted is preferred. One generated morsel over cheaper data (50 per unit) must not move
    // it, which
    // a decay per flush did: its average then held little more than that morsel.
    PathChoice choice = new PathChoice();
    for (int morsel = 0; morsel < 10; morsel++) {
      for (int flush = 0; flush < 100; flush++) {
        choice.add(GENERATED, 100, 1);
        choice.add(INTERPRETED, 90, 1);
      }
      choice.endMorsel();
    }
    assertTrue(choice.preferred(INTERPRETED));
    for (int flush = 0; flush < 100; flush++) {
      assertFalse(choice.add(GENERATED, 50, 1), "flush " + flush);
    }
    assertTrue(choice.preferred(INTERPRETED));
  }
}
