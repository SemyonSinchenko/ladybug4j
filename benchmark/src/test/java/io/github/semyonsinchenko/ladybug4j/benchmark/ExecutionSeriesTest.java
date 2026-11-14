package io.github.semyonsinchenko.ladybug4j.benchmark;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** The execution series of change 124.10 (design D4): order, warm-up marking, and sampling. */
class ExecutionSeriesTest {

  @Test
  void aWarmupCurveListsEveryExecutionInOrder() {
    ExecutionSeries series = new ExecutionSeries(0);
    for (int i = 0; i < 300; i++) {
      series.add(1_000 + i);
    }
    series.endWarmup();
    for (int i = 0; i < 30; i++) {
      series.add(2_000 + i);
    }
    Map<String, Object> json = series.toJson();
    assertEquals(330L, json.get("executions"));
    assertEquals(300L, json.get("warmupExecutions"));
    assertEquals(false, json.get("sampled"));
    assertNull(json.get("index"));
    List<?> nanos = (List<?>) json.get("nanos");
    assertEquals(330, nanos.size());
    assertEquals(1_000L, nanos.getFirst());
    assertEquals(1_299L, nanos.get(299));
    assertEquals(2_000L, nanos.get(300));
    assertEquals(2_029L, nanos.getLast());
  }

  @Test
  void exactlyTheLimitIsKeptWhole() {
    ExecutionSeries series = new ExecutionSeries(0);
    for (int i = 0; i < ExecutionSeries.LIMIT; i++) {
      series.add(i);
    }
    Map<String, Object> json = series.toJson();
    assertEquals(false, json.get("sampled"));
    assertEquals(ExecutionSeries.LIMIT, ((List<?>) json.get("nanos")).size());
  }

  @Test
  void aLongSeriesKeepsTheFirstTenThousandAndSamplesTheRest() {
    ExecutionSeries series = new ExecutionSeries(7);
    series.endWarmup();
    for (long i = 0; i < 50_000; i++) {
      series.add(i * 3); // the time encodes the execution number
    }
    Map<String, Object> json = series.toJson();
    assertEquals(50_000L, json.get("executions"));
    assertEquals(0L, json.get("warmupExecutions"));
    assertEquals(true, json.get("sampled"));
    List<?> index = (List<?>) json.get("index");
    List<?> nanos = (List<?>) json.get("nanos");
    assertEquals(20_000, index.size());
    assertEquals(20_000, nanos.size());
    long previous = -1;
    boolean beyondTheLimit = false;
    for (int i = 0; i < index.size(); i++) {
      long execution = ((Number) index.get(i)).longValue();
      if (i < ExecutionSeries.COMPLETE) {
        assertEquals(i, execution, "the first 10,000 are complete");
      }
      assertTrue(execution > previous && execution < 50_000, "ascending and in range");
      assertEquals(execution * 3, ((Number) nanos.get(i)).longValue(), "time of " + execution);
      beyondTheLimit |= execution >= ExecutionSeries.LIMIT;
      previous = execution;
    }
    assertTrue(beyondTheLimit, "the sample covers executions after the first 20,000");
  }

  @Test
  void theSameSeedSamplesTheSamePositions() {
    ExecutionSeries first = new ExecutionSeries(3);
    ExecutionSeries second = new ExecutionSeries(3);
    for (int i = 0; i < 30_000; i++) {
      first.add(i);
      second.add(i);
    }
    assertEquals(first.toJson(), second.toJson());
    assertFalse(first.toJson().get("index") == null);
  }
}
