package io.github.semyonsinchenko.ladybug4j.main.planner;

import static org.junit.jupiter.api.Assertions.assertEquals;

import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundStatement;
import io.github.semyonsinchenko.ladybug4j.planner.Planner;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalPlan;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

/** Plans are deterministic across repeated and concurrent planning. */
class PlannerDeterminismTest {

  private static final int REPEATS = 4;

  @Test
  void repeatedPlanningIsStructurallyEqual() {
    for (int query = 1; query <= 30; query++) {
      BoundStatement bound = PlannerFixtures.bind(PlannerFixtures.benchmarkQuery(query));
      LogicalPlan first = Planner.plan(bound);
      for (int i = 0; i < REPEATS; i++) {
        LogicalPlan again = Planner.plan(bound);
        assertEquals(first, again, "q" + query);
        assertEquals(first.explain(), again.explain(), "q" + query);
      }
      // Planning from a fresh bind of the same text is equal too.
      assertEquals(first, PlannerFixtures.benchmark(query), "q" + query);
    }
  }

  @Test
  void concurrentPlanningIsStructurallyEqual() throws Exception {
    List<BoundStatement> bound = new ArrayList<>();
    List<String> expected = new ArrayList<>();
    for (int query = 1; query <= 30; query++) {
      bound.add(PlannerFixtures.bind(PlannerFixtures.benchmarkQuery(query)));
      expected.add(Planner.plan(bound.getLast()).explain());
    }
    ExecutorService executor = Executors.newFixedThreadPool(4);
    try {
      List<Future<String>> futures = new ArrayList<>();
      for (int round = 0; round < REPEATS; round++) {
        for (BoundStatement statement : bound) {
          futures.add(executor.submit(() -> Planner.plan(statement).explain()));
        }
      }
      for (int i = 0; i < futures.size(); i++) {
        assertEquals(
            expected.get(i % 30), futures.get(i).get(60, TimeUnit.SECONDS), "q" + (i % 30 + 1));
      }
    } finally {
      executor.shutdownNow();
      if (!executor.awaitTermination(30, TimeUnit.SECONDS)) {
        throw new AssertionError("planner executor did not terminate");
      }
    }
  }
}
