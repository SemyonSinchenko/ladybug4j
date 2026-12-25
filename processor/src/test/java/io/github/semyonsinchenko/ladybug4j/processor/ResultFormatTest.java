package io.github.semyonsinchenko.ladybug4j.processor;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionForm;
import io.github.semyonsinchenko.ladybug4j.expression.DataPos;
import io.github.semyonsinchenko.ladybug4j.processor.result.ArrowResultFormat;
import io.github.semyonsinchenko.ladybug4j.processor.result.ResultBatch;
import io.github.semyonsinchenko.ladybug4j.processor.result.ResultCollector;
import io.github.semyonsinchenko.ladybug4j.processor.result.ResultHolder;
import io.github.semyonsinchenko.ladybug4j.processor.result.ResultStream;
import io.github.semyonsinchenko.ladybug4j.processor.spi.ResultContext;
import io.github.semyonsinchenko.ladybug4j.processor.spi.ResultLease;
import io.github.semyonsinchenko.ladybug4j.processor.spi.ResultUnit;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * The pipeline-runtime requirement "Result formats": the root collector drives a format plugin's
 * writer with the same expansion, hand-off and memory rules as the built-in Arrow format.
 */
class ResultFormatTest {

  private final MemoryGovernor governor = new MemoryGovernor(1L << 32, new MemoryMetrics());

  @Test
  @Timeout(60)
  void aFormatPluginSeesEveryExpandedRowOnce() {
    int batches = 12;
    int rows = 700;
    int second = 3;
    long multiplicity = 2;
    for (int threads : new int[] {1, 3}) {
      List<String> lines = new ArrayList<>();
      long unitRows = 0;
      try (TaskScheduler scheduler = TaskScheduler.create(threads);
          MemoryScope scope = MemoryScope.create("format", ScopeRole.QUERY)) {
        ExecutionContext context = TestPlans.context(governor, scope, options(threads));
        PhysicalPlan plan = twoGroups(batches, rows, second, multiplicity);
        try (ResultBatches.Stream started =
            ResultBatches.start(
                scheduler, plan, context, 1L << 40, new TextResultFormat("text", 1000))) {
          ResultStream stream = started.stream();
          assertEquals("text", stream.format());
          for (ResultUnit unit = stream.nextUnit(); unit != null; unit = stream.nextUnit()) {
            TextResultFormat.TextUnit text =
                assertInstanceOf(TextResultFormat.TextUnit.class, unit);
            assertTrue(text.rowCount() <= 1000, "unit rows " + text.rowCount());
            unitRows += text.rowCount();
            lines.addAll(text.lines());
            text.close();
          }
        }
      }
      List<String> expected = new ArrayList<>();
      for (long value = 0; value < (long) batches * rows; value++) {
        for (int j = 0; j < second; j++) {
          for (int copy = 0; copy < multiplicity; copy++) {
            expected.add(value + "|" + j);
          }
        }
      }
      Collections.sort(expected);
      Collections.sort(lines);
      assertEquals(expected.size(), unitRows, threads + " threads");
      assertEquals(expected, lines, threads + " threads");
    }
  }

  @Test
  @Timeout(60)
  void pluginUnitsOutliveTheStreamAndHoldTheResultMemory() {
    try (TaskScheduler scheduler = TaskScheduler.create(1);
        MemoryScope scope = MemoryScope.create("outlive", ScopeRole.QUERY)) {
      ExecutionContext context = TestPlans.context(governor, scope, options(1));
      ResultHolder holder;
      TextResultFormat.TextUnit kept;
      try (ResultBatches.Stream started =
          ResultBatches.start(
              scheduler, numbers(4, 100), context, 1L << 40, new TextResultFormat("text", 50))) {
        holder = started.holder();
        kept = (TextResultFormat.TextUnit) started.stream().nextUnit();
        assertEquals(50, kept.rowCount());
      }
      assertFalse(holder.isClosed(), "the kept unit's lease holds the result's memory");
      assertEquals(kept.leasedBytes(), holder.governor().outstandingBytes());
      assertEquals(50, kept.lines().size());
      kept.close();
      assertTrue(holder.isClosed(), "the last lease closed the result's memory");
      assertEquals(0, holder.governor().outstandingBytes());
    }
  }

  @Test
  @Timeout(60)
  void pluginUnitsParkWorkersUnderASlowConsumer() throws Exception {
    int workers = 2;
    try (TaskScheduler scheduler = TaskScheduler.create(workers);
        MemoryScope scope = MemoryScope.create("slow", ScopeRole.QUERY)) {
      ExecutionContext context = TestPlans.context(governor, scope, options(workers));
      ResultHolder holder;
      try (ResultBatches.Stream started =
          ResultBatches.start(
              scheduler, numbers(50, 2048), context, 1L << 40, new TextResultFormat("one", 1))) {
        holder = started.holder();
        ResultStream stream = started.stream();
        ResultUnit first = stream.nextUnit();
        await(() -> stream.parkedWorkers() == workers, "both workers parked");
        assertEquals(stream.handOffCapacity(), stream.queuedBatches());
        first.close();
        long rows = 1;
        for (ResultUnit unit = stream.nextUnit(); unit != null; unit = stream.nextUnit()) {
          assertEquals(1, unit.rowCount());
          rows += unit.rowCount();
          unit.close();
        }
        assertEquals(50L * 2048, rows);
      }
      assertTrue(holder.isClosed());
      assertEquals(0, holder.governor().outstandingBytes());
    }
  }

  @Test
  @Timeout(60)
  void arrowConsumersRefuseOtherFormatsWithoutTakingAUnit() {
    try (TaskScheduler scheduler = TaskScheduler.create(1);
        MemoryScope scope = MemoryScope.create("refuse", ScopeRole.QUERY)) {
      ExecutionContext context = TestPlans.context(governor, scope, options(1));
      ResultHolder holder;
      try (ResultBatches.Stream started =
          ResultBatches.start(
              scheduler, numbers(2, 10), context, 1L << 40, new TextResultFormat("text", 100))) {
        holder = started.holder();
        IllegalStateException refused =
            assertThrows(IllegalStateException.class, () -> started.stream().next());
        assertTrue(refused.getMessage().contains("text format"), refused.getMessage());
        ResultUnit unit = started.stream().nextUnit();
        assertEquals(20, unit.rowCount());
        unit.close();
        assertNull(started.stream().nextUnit());
      }
      assertTrue(holder.isClosed());
    }
  }

  @Test
  void theArrowFormatOpensOnlyOnTheEnginesContext() {
    ResultContext foreign =
        new ResultContext() {
          @Override
          public List<String> columnNames() {
            return List.of("c");
          }

          @Override
          public List<LogicalType> columnTypes() {
            return List.of(LogicalType.of(LogicalTypeId.INT64));
          }

          @Override
          public int vectorCapacity() {
            return 2048;
          }

          @Override
          public ResultLease lease(long bytes) {
            throw new UnsupportedOperationException();
          }
        };
    assertThrows(IllegalArgumentException.class, () -> ArrowResultFormat.INSTANCE.open(foreign));
    assertEquals("arrow", ArrowResultFormat.INSTANCE.name());
  }

  @Test
  @Timeout(60)
  void theDefaultFormatIsArrow() {
    try (TaskScheduler scheduler = TaskScheduler.create(1);
        MemoryScope scope = MemoryScope.create("default", ScopeRole.QUERY)) {
      ExecutionContext context = TestPlans.context(governor, scope, options(1));
      try (ResultBatches.Drained drained =
          ResultBatches.execute(scheduler, numbers(3, 10), context)) {
        assertEquals("arrow", drained.stream().format());
        assertEquals(30, drained.rowCount());
        for (ResultBatch batch : drained.batches()) {
          assertInstanceOf(ResultUnit.class, batch);
        }
      }
    }
  }

  /** Chunk 0 holds {@code rows} values per batch, chunk 1 the values {@code 0..second-1}. */
  private static PhysicalPlan twoGroups(int batches, int rows, int second, long multiplicity) {
    TestPlans.NumberSource source =
        new TestPlans.NumberSource(
            0, batches, rows, SelectionForm.ALL, second, multiplicity, 0, null);
    ResultSetDescriptor descriptor = TestPlans.descriptor(1, 1);
    ResultCollector sink =
        new ResultCollector(
            1,
            source,
            true,
            List.of("a", "b"),
            List.of(LogicalTypeId.INT64, LogicalTypeId.INT64),
            List.of(new DataPos(0, 0), new DataPos(1, 0)),
            new int[] {0, 1},
            descriptor);
    return TestPlans.plan(descriptor, source, sink);
  }

  private static PhysicalPlan numbers(int batches, int rows) {
    TestPlans.NumberSource source = TestPlans.NumberSource.of(0, batches, rows, SelectionForm.ALL);
    ResultSetDescriptor descriptor = TestPlans.descriptor(1);
    ResultCollector sink =
        new ResultCollector(
            1,
            source,
            true,
            List.of("c"),
            List.of(LogicalTypeId.INT64),
            List.of(new DataPos(0, 0)),
            new int[] {0},
            descriptor);
    return TestPlans.plan(descriptor, source, sink);
  }

  private static ExecutionOptions options(int threads) {
    return new ExecutionOptions(threads, Duration.ofMinutes(1), Duration.ofSeconds(10));
  }

  private static void await(BooleanSupplier condition, String what) throws InterruptedException {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
    while (!condition.getAsBoolean()) {
      if (System.nanoTime() > deadline) {
        throw new AssertionError("timed out waiting until " + what);
      }
      Thread.sleep(2);
    }
  }
}
