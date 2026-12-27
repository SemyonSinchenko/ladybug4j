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
 * {@code MIN}/{@code MAX} of one 2048-row batch into one entry through the per-row replace step of
 * the one-entry path ({@code AggregateFunction.offerAll} and its per-type loop), the values in a
 * batch declared to may hold nulls, so the null-free batch extreme does not take it. A smoke
 * measurement, not a benchmark conclusion.
 */
@State(Scope.Thread)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
public class OneEntryMinMaxBenchmark {

  private static final int ROWS = 2048;

  @Param({"INT64", "INT32", "DOUBLE"})
  public String type;

  @Param({"MIN", "MAX"})
  public String kind;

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
    scope = MemoryScope.create("one-entry-min-max-benchmark", ScopeRole.WORKER);
    state = DataChunkState.create(ROWS, governor, scope);
    PhysicalTypeId physical = PhysicalTypeId.valueOf(type);
    boolean narrow = physical == PhysicalTypeId.INT32;
    values =
        ValueVector.allocate(
            VectorLayout.fixedWidth(narrow ? 4 : 8, true), ROWS, state, governor, scope);
    values.setBaseAndCount(0, ROWS);
    VectorView out = values.openWriteView(0, ROWS);
    Random random = new Random(13519);
    for (int row = 0; row < ROWS; row++) {
      if (physical == PhysicalTypeId.INT64) {
        out.setLong(row, random.nextLong());
      } else if (narrow) {
        out.setInt(row, random.nextInt());
      } else {
        out.setDouble(row, (random.nextDouble() - 0.5) * 1e6);
      }
    }
    values.view().declareMayHaveNulls();
    all = SelectionVector.all(0, ROWS);
    positions = new int[ROWS];
    for (int row = 0; row < ROWS; row++) {
      positions[row] = row;
    }
    function = new AggregateFunction(AggregateKind.valueOf(kind), physical, 0);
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

  /** Fixed-width values store no bytes out of line. */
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
