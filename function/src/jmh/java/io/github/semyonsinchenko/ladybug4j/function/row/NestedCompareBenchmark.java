package io.github.semyonsinchenko.ladybug4j.function.row;

import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunkState;
import io.github.semyonsinchenko.ladybug4j.common.vector.NestedVectors;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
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
 * Change 135.19: native lexicographic comparison of 2048 pairs of lists ({@code
 * NestedValues.compare}), whose leaf pass runs the leaf type's comparison loop ({@code
 * compareLeaves}). Each list has eight elements drawn from four values, so pairs often share a
 * prefix and the leaf loop resolves most of the elements. A smoke measurement, not a benchmark
 * conclusion.
 */
@State(Scope.Thread)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
public class NestedCompareBenchmark {

  private static final int ROWS = 2048;
  private static final int ELEMENTS = 8;

  @Param({"INT64", "INT32", "DOUBLE"})
  public String leaf;

  private MemoryScope scope;
  private DataChunkState state;
  private ValueVector left;
  private ValueVector right;
  private KeyShape shape;
  private NestedValues values;
  private int[] positions;
  private int[] out;

  @Setup(Level.Trial)
  public void open() {
    MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());
    scope = MemoryScope.create("nested-compare-benchmark", ScopeRole.WORKER);
    state = DataChunkState.create(ROWS, governor, scope);
    LogicalType type = LogicalType.list(LogicalType.of(LogicalTypeId.valueOf(leaf)));
    shape = KeyShape.of(type);
    Random random = new Random(13519);
    left = lists(type, random, governor);
    right = lists(type, random, governor);
    values = new NestedValues(shape, governor);
    positions = new int[ROWS];
    for (int row = 0; row < ROWS; row++) {
      positions[row] = row;
    }
    out = new int[ROWS];
  }

  private ValueVector lists(LogicalType type, Random random, MemoryGovernor governor) {
    ValueVector vector =
        ValueVector.allocate(NestedVectors.layoutOf(type), ROWS, state, governor, scope, 0);
    ValueVector child = vector.child(0);
    vector.ensureChildCapacity(0, ROWS * ELEMENTS);
    for (int row = 0; row < ROWS; row++) {
      vector.setNonNull(row);
      for (int e = 0; e < ELEMENTS; e++) {
        int element = row * ELEMENTS + e;
        child.setNonNull(element);
        int value = random.nextInt(4);
        switch (leaf) {
          case "INT32" -> child.setInt(element, value);
          case "DOUBLE" -> child.setLong(element, Double.doubleToRawLongBits(value));
          default -> child.setLong(element, value);
        }
      }
      vector.setListOffset(row, row * ELEMENTS);
      vector.setListOffset(row + 1, (row + 1) * ELEMENTS);
    }
    child.setBaseAndCount(0, ROWS * ELEMENTS);
    vector.setBaseAndCount(0, ROWS);
    return vector;
  }

  @Benchmark
  public int[] compareBatch() {
    values.compare(shape, left.view(), positions, shape, right.view(), positions, ROWS, out);
    return out;
  }

  @TearDown(Level.Trial)
  public void close() {
    values.close();
    left.close();
    right.close();
    state.close();
    scope.close();
  }
}
