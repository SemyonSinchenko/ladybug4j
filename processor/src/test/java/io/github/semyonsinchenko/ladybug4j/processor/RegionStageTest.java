package io.github.semyonsinchenko.ladybug4j.processor;

import static io.github.semyonsinchenko.ladybug4j.processor.TestPlans.call;
import static io.github.semyonsinchenko.ladybug4j.processor.TestPlans.literal;
import static io.github.semyonsinchenko.ladybug4j.processor.TestPlans.ref;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionForm;
import io.github.semyonsinchenko.ladybug4j.expression.DataPos;
import io.github.semyonsinchenko.ladybug4j.processor.result.ResultCollector;
import io.github.semyonsinchenko.ladybug4j.processor.testing.ScriptedCapacity;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * The processor seam of region stages: a {@link RegionStage} bound through {@link StageBindings}
 * replaces the operator instances of its region. A test stage that delegates to the region's own
 * scalar operators gives the same rows, per-operator profile rows, and cleanup as the unbound run,
 * and an empty binding changes nothing.
 */
class RegionStageTest {

  private static final QueryProfile.Metric[] ROW_METRICS = {
    QueryProfile.Metric.OUTPUT_ROWS,
    QueryProfile.Metric.SELECTED_ROWS,
    QueryProfile.Metric.SCALAR_ROWS,
    QueryProfile.Metric.BATCHES
  };

  /** Delegates to the region's operators, creating them over the stage's input. */
  private static final class DelegatingStage implements RegionStage {
    final List<PhysicalOperator> operators;
    final AtomicInteger created = new AtomicInteger();

    DelegatingStage(List<PhysicalOperator> operators) {
      this.operators = operators;
    }

    @Override
    public OperatorLocalState createLocalState(WorkerContext worker, OperatorLocalState input) {
      created.incrementAndGet();
      List<OperatorLocalState> states = new ArrayList<>();
      OperatorLocalState state = input;
      for (PhysicalOperator operator : operators) {
        state = operator.createLocalState(worker, state);
        states.add(state);
      }
      OperatorLocalState last = state;
      return new OperatorLocalState() {
        @Override
        public boolean getNextTuple() {
          return last.getNextTuple();
        }

        @Override
        public void close() {
          for (int i = states.size() - 1; i >= 0; i--) {
            states.get(i).close();
          }
        }
      };
    }
  }

  private record Outcome(List<List<Object>> rows, QueryProfile profile) {}

  @ParameterizedTest
  @ValueSource(ints = {1, 4})
  @Timeout(60)
  void aDelegatingStageEqualsTheUnboundRunAndAnEmptyBindingChangesNothing(int threads) {
    TestPlans.NumberSource source = TestPlans.NumberSource.of(0, 40, 300, SelectionForm.BITMASK);
    Filter filter =
        new Filter(
            1,
            source,
            call("GREATER_THAN", ref(LogicalTypeId.INT64, 0, 0), literal(LogicalTypeId.INT64, 50L)),
            new int[] {0});
    Projection projection =
        new Projection(
            2,
            filter,
            List.of("c0.0 > 100"),
            List.of(
                new ExpressionStageRegion.Computed(
                    call(
                        "GREATER_THAN",
                        ref(LogicalTypeId.INT64, 0, 0),
                        literal(LogicalTypeId.INT64, 100L)),
                    new DataPos(0, 1),
                    false)),
            new int[0],
            new int[] {0});
    ResultSetDescriptor descriptor = TestPlans.descriptor(2);
    ResultCollector sink =
        new ResultCollector(
            3,
            projection,
            true,
            List.of("v", "big"),
            List.of(LogicalTypeId.INT64, LogicalTypeId.BOOL),
            List.of(new DataPos(0, 0), new DataPos(0, 1)),
            new int[] {0},
            descriptor);
    ExpressionStageRegion region =
        new ExpressionStageRegion(
            List.of(1, 2),
            List.of(new DataPos(0, 0)),
            List.of(new DataPos(0, 1)),
            List.of(
                new ExpressionStageRegion.FilterStep(1, filter.predicate(), 0, List.of(0)),
                new ExpressionStageRegion.ProjectionStep(
                    2, projection.computed(), List.of(), List.of(0))),
            Set.of());
    List<PhysicalOperator> chain = List.of(source, filter, projection, sink);
    Pipeline pipeline = new Pipeline(0, chain, List.of(), descriptor, List.of(region));
    PhysicalPlan plan =
        new PhysicalPlan(sink, List.of(pipeline), TestPlans.byId(chain), List.of("v", "big"));

    Outcome unbound = run(plan, threads, StageBindings.NONE);
    Outcome empty = run(plan, threads, new StageBindings(Map.of()));
    DelegatingStage stage = new DelegatingStage(List.of(filter, projection));
    Outcome bound = run(plan, threads, new StageBindings(Map.of(1, stage)));

    assertTrue(stage.created.get() >= 1, "every worker creates the stage's state");
    assertTrue(stage.created.get() <= threads);
    // Every third row of 40 batches of 300, less the 17 selected values of batch 0 up to 50.
    assertEquals(40 * 100 - 17, unbound.rows().size());
    for (Outcome other : List.of(empty, bound)) {
      assertEquals(sorted(unbound.rows()), sorted(other.rows()));
      for (QueryProfile.Metric metric : ROW_METRICS) {
        for (int operator = 0; operator < 4; operator++) {
          assertEquals(
              unbound.profile().get(metric, operator),
              other.profile().get(metric, operator),
              metric + " of #" + operator);
        }
      }
    }
  }

  private static Outcome run(PhysicalPlan plan, int threads, StageBindings bindings) {
    MemoryGovernor governor = new MemoryGovernor(1L << 30, new MemoryMetrics());
    ExecutionOptions options = ScriptedCapacity.fit(ExecutionOptions.withThreads(threads));
    List<List<Object>> rows = new ArrayList<>();
    ExecutionContext context;
    try (TaskScheduler scheduler = TaskScheduler.create(threads)) {
      MemoryScope scope = MemoryScope.create("region-stage", ScopeRole.QUERY);
      context = ExecutionContext.create(TestPlans.noStorage(), governor, scope, options, bindings);
      try (ResultBatches.Drained table = ResultBatches.execute(scheduler, plan, context)) {
        for (long row = 0; row < table.rowCount(); row++) {
          rows.add(List.of(table.getLong(row, 0), table.getBoolean(row, 1)));
        }
      } finally {
        scope.close();
      }
    }
    assertEquals(0, governor.outstandingBytes(), "native bytes back at the baseline");
    assertEquals(0, governor.metrics().snapshot().leasesOutstanding(), "leases released");
    return new Outcome(rows, context.profile());
  }

  private static List<String> sorted(List<List<Object>> rows) {
    List<String> rendered = new ArrayList<>();
    for (List<Object> row : rows) {
      rendered.add(row.toString());
    }
    rendered.sort(null);
    return rendered;
  }
}
