package io.github.semyonsinchenko.ladybug4j.common.vector;

import io.github.semyonsinchenko.ladybug4j.common.contract.Limits;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import java.util.concurrent.TimeUnit;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Level;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.TearDown;

/** Per-row checked accessors versus one validated view per batch, over 2,048 fixed-width rows. */
@State(Scope.Thread)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
public class VectorViewBenchmark {

  private static final int ROWS = Limits.DEFAULT_VECTOR_CAPACITY;

  @Param({"false", "true"})
  public boolean nulls;

  private MemoryScope scope;
  private ValueVector vector;

  @Setup(Level.Trial)
  public void setUp() {
    MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());
    scope = MemoryScope.create("bench", ScopeRole.WORKER);
    DataChunkState state = DataChunkState.create(ROWS, governor, scope);
    vector = ValueVector.allocate(VectorLayout.fixedWidth(8, true), ROWS, state, governor, scope);
    for (int row = 0; row < ROWS; row++) {
      vector.setLong(row, row);
      if (nulls && row % 10 == 0) {
        vector.setNull(row);
      }
    }
    vector.setBaseAndCount(0, ROWS);
  }

  @TearDown(Level.Trial)
  public void tearDown() {
    vector.close();
    scope.close();
  }

  @Benchmark
  public long perRowAccessors() {
    long sum = 0;
    for (int row = 0; row < ROWS; row++) {
      if (!vector.isNull(row)) {
        sum += vector.getLong(row);
      }
    }
    return sum;
  }

  @Benchmark
  public long batchView() {
    VectorView view = vector.view();
    boolean mayHaveNulls = view.mayHaveNulls();
    long sum = 0;
    for (int row = 0; row < view.count(); row++) {
      if (!mayHaveNulls || view.isValid(row)) {
        sum += view.getLong(row);
      }
    }
    return sum;
  }
}
