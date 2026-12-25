package io.github.semyonsinchenko.ladybug4j.processor;

import static org.junit.jupiter.api.Assertions.assertEquals;

import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryManager;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.spill.MemoryPlanner;
import io.github.semyonsinchenko.ladybug4j.common.spill.QueryMemoryPlan;
import io.github.semyonsinchenko.ladybug4j.common.spill.SpillManager;
import io.github.semyonsinchenko.ladybug4j.common.spill.SpillOptions;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.processor.accumulate.AccumulateConsumer;
import io.github.semyonsinchenko.ladybug4j.processor.accumulate.AccumulateRun;
import io.github.semyonsinchenko.ladybug4j.processor.accumulate.FactorizedTable;
import io.github.semyonsinchenko.ladybug4j.processor.accumulate.OperatorSpill;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Spill "Amortized grant checks" for accumulate consumers: a table whose buffers all grow by their
 * rows covers one block of rows per check; a string or nested column measures at every block.
 */
class AccumulateGrantCheckTest {

  private static final VectorLayout ID = VectorLayout.internalId(true);
  private static final VectorLayout LONG = VectorLayout.fixedWidth(8, true);
  private static final FactorizedTable.Shape FLAT_AND_LIST =
      new FactorizedTable.Shape(new int[] {1}, new int[][] {{0}});

  @TempDir Path temp;

  private final MemoryGovernor governor = new MemoryGovernor(1L << 32, new MemoryMetrics());
  private final MemoryScope scope = MemoryScope.create("accumulate", ScopeRole.QUERY);
  private SpillManager spill;
  private QueryMemoryPlan plan;

  @BeforeEach
  void open() {
    spill = SpillManager.open(new SpillOptions(temp, 0));
    MemoryManager manager = new MemoryManager(1L << 32, 1L << 32, Duration.ofSeconds(5));
    plan =
        new MemoryPlanner(manager, spill, MemoryPlanner.Settings.defaults()).openQuery(governor, 3);
  }

  @AfterEach
  void close() {
    plan.close();
    spill.close();
    scope.close();
  }

  private int rowsPerCheck(List<VectorLayout> payloads) {
    OperatorSpill operator = new OperatorSpill(plan, 1, "a", governor.metrics());
    try (AccumulateConsumer consumer =
        new AccumulateConsumer(
            new AccumulateRun.Home(operator, "a0", FLAT_AND_LIST, payloads),
            1,
            0,
            governor,
            scope,
            2_048)) {
      return consumer.rowsPerCheck();
    }
  }

  @Test
  void fixedWidthTablesCoverOneBlockOfRows() {
    assertEquals(2_048, rowsPerCheck(List.of(ID, LONG)));
  }

  @Test
  void aStringListOrFlatColumnMeasuresEveryBlock() {
    assertEquals(0, rowsPerCheck(List.of(VectorLayout.utf8(true), LONG)));
    assertEquals(0, rowsPerCheck(List.of(ID, VectorLayout.utf8(true))));
  }
}
