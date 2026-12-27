package io.github.semyonsinchenko.ladybug4j.function.aggregate;

import io.github.semyonsinchenko.ladybug4j.common.contract.Types.PhysicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunkState;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorView;
import java.lang.foreign.Arena;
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
 * One grouped update of a 2048-tuple batch, as the hash aggregate's worker runs it - the entries
 * re-pointed at their groups, then {@code updateEach} - over {@code groups} groups spread over
 * {@code areas} native state areas (hash-table chunks). A smoke measurement, not a benchmark
 * conclusion.
 */
@State(Scope.Thread)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
public class GroupedAggregateBenchmark {

  private static final int ROWS = 2048;

  @Param({"SUM", "COUNT_STAR", "MAX"})
  public String kind;

  @Param({"INT64", "INT32"})
  public String type;

  @Param({"100"})
  public int groups;

  @Param({"1", "4"})
  public int areas;

  private Arena arena;
  private MemoryScope scope;
  private DataChunkState state;
  private ValueVector values;
  private int[] positions;
  private int[] areaOf;
  private int[] groupOf;
  private AggregateFunction function;
  private AggregateEntries entries;

  @Setup(Level.Trial)
  public void open() {
    MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());
    scope = MemoryScope.create("grouped-aggregate-benchmark", ScopeRole.WORKER);
    state = DataChunkState.create(ROWS, governor, scope);
    boolean wide = type.equals("INT64");
    values =
        ValueVector.allocate(
            VectorLayout.fixedWidth(wide ? 8 : 4, true), ROWS, state, governor, scope);
    values.setBaseAndCount(0, ROWS);
    VectorView out = values.openWriteView(0, ROWS);
    Random random = new Random(13518);
    for (int row = 0; row < ROWS; row++) {
      if (wide) {
        out.setLong(row, random.nextInt(1_000_000));
      } else {
        out.setInt(row, random.nextInt(1_000_000));
      }
    }
    positions = new int[ROWS];
    areaOf = new int[ROWS];
    groupOf = new int[ROWS];
    for (int row = 0; row < ROWS; row++) {
      positions[row] = row;
      areaOf[row] = random.nextInt(areas);
      groupOf[row] = random.nextInt(groups);
    }
    AggregateKind aggregate = AggregateKind.valueOf(kind);
    function =
        new AggregateFunction(
            aggregate,
            aggregate == AggregateKind.COUNT_STAR
                ? null
                : wide ? PhysicalTypeId.INT64 : PhysicalTypeId.INT32,
            0);
    entries = new AggregateEntries(ROWS);
    arena = Arena.ofShared();
    int capacity = 2048;
    for (int a = 0; a < areas; a++) {
      MemorySegment region = arena.allocate((long) capacity * function.stateBytes() + 64, 16);
      entries.defineSlot(a, region, 0, capacity, NO_STRINGS);
    }
  }

  @Benchmark
  public AggregateEntries updateBatch() {
    for (int t = 0; t < ROWS; t++) {
      entries.point(t, areaOf[t], groupOf[t]);
    }
    function.updateEach(
        entries,
        ROWS,
        function.kind() == AggregateKind.COUNT_STAR ? null : values.view(),
        positions,
        1);
    return entries;
  }

  @Benchmark
  public int groupOnly() {
    for (int t = 0; t < ROWS; t++) {
      entries.point(t, areaOf[t], groupOf[t]);
    }
    return entries.groupByArea(ROWS);
  }

  @TearDown(Level.Trial)
  public void close() {
    values.close();
    state.close();
    scope.close();
    arena.close();
  }

  /** Integer state stores no bytes out of line. */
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
