package io.github.semyonsinchenko.ladybug4j.function.aggregate;

import io.github.semyonsinchenko.ladybug4j.common.contract.Types.PhysicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunkState;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorView;
import java.lang.foreign.MemorySegment;
import java.util.Random;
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

/**
 * Floating {@code MIN}/{@code MAX} of one 2048-row batch into one entry, as the branch-free batch
 * extreme under the total order ({@code extreme}, a null-free batch) or the per-row replace step
 * ({@code perRow}, the same values in a batch declared to may hold nulls). A smoke measurement, not
 * a benchmark conclusion.
 */
@State(Scope.Thread)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
public class FloatingMinMaxBenchmark {

  private static final int ROWS = 2048;

  @Param({"DOUBLE", "FLOAT"})
  public String type;

  @Param({"MIN", "MAX"})
  public String kind;

  @Param({"extreme", "perRow"})
  public String path;

  private MemoryScope scope;
  private DataChunkState state;
  private ValueVector values;
  private SelectionVector all;
  private int[] positions;
  private AggregateFunction function;
  private AggregateEntries entries;

  @Setup(Level.Trial)
  public void open() {
    MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());
    scope = MemoryScope.create("floating-min-max-benchmark", ScopeRole.WORKER);
    state = DataChunkState.create(ROWS, governor, scope);
    boolean isDouble = type.equals("DOUBLE");
    values =
        ValueVector.allocate(
            VectorLayout.fixedWidth(isDouble ? 8 : 4, true), ROWS, state, governor, scope);
    values.setBaseAndCount(0, ROWS);
    VectorView out = values.openWriteView(0, ROWS);
    Random random = new Random(13515);
    for (int row = 0; row < ROWS; row++) {
      double value = (random.nextDouble() - 0.5) * 1e6;
      if (isDouble) {
        out.setDouble(row, value);
      } else {
        out.setFloat(row, (float) value);
      }
    }
    if (path.equals("perRow")) {
      values.view().declareMayHaveNulls();
    }
    all = SelectionVector.all(0, ROWS);
    positions = new int[ROWS];
    for (int row = 0; row < ROWS; row++) {
      positions[row] = row;
    }
    function =
        new AggregateFunction(
            AggregateKind.valueOf(kind),
            isDouble ? PhysicalTypeId.DOUBLE : PhysicalTypeId.FLOAT,
            0);
    entries = new AggregateEntries(1);
    MemorySegment region = MemorySegment.ofArray(new byte[function.stateBytes()]);
    entries.set(0, region, 0, 1, 0, NO_STRINGS);
  }

  @Benchmark
  public AggregateEntries offerBatch() {
    function.updateAll(entries, 0, values, all, positions, ROWS, 1);
    return entries;
  }

  @TearDown(Level.Trial)
  public void close() {
    values.close();
    state.close();
    scope.close();
  }

  /** Floating values store no bytes out of line. */
  private static final ByteStore NO_STRINGS =
      new ByteStore() {
        @Override
        public MemorySegment buffer(int index) {
          throw new UnsupportedOperationException();
        }

        @Override
        public long append(MemorySegment source, long offset, int length) {
          throw new UnsupportedOperationException();
        }

        @Override
        public long allocate(int length) {

          throw new UnsupportedOperationException();
        }

        @Override
        public void addGarbage(long bytes) {}
      };
}
