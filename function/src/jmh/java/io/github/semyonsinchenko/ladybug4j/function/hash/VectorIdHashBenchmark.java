package io.github.semyonsinchenko.ladybug4j.function.hash;

import io.github.semyonsinchenko.ladybug4j.common.compat.InternalId;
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
 * Stage-21 smoke case (design D13, D14): the native internal-ID hash of one 2048-row, null-free key
 * batch over an {@code ALL} selection on the scalar loop or the Vector API path, with one or three
 * table IDs. A smoke measurement, not a benchmark conclusion.
 */
@State(Scope.Thread)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
public class VectorIdHashBenchmark {

  private static final int ROWS = 2048;

  @Param({"false", "true"})
  public boolean vector;

  @Param({"1", "3"})
  public int tables;

  private MemoryScope scope;
  private DataChunkState state;
  private ValueVector keys;
  private ValueVector hashes;
  private VectorView out;
  private SelectionVector all;

  @Setup(Level.Trial)
  public void open() {
    MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());
    scope = MemoryScope.create("id-hash-benchmark", ScopeRole.WORKER);
    state = DataChunkState.create(ROWS, governor, scope);
    keys = ValueVector.allocate(VectorLayout.internalId(), ROWS, state, governor, scope);
    Random random = new Random(9);
    keys.setBaseAndCount(0, ROWS);
    for (int row = 0; row < ROWS; row++) {
      keys.setId(row, new InternalId(random.nextInt(tables), random.nextInt(1_000_000)));
    }
    hashes = ValueVector.allocate(VectorLayout.fixedWidth(8, false), ROWS, state, governor, scope);
    out = hashes.openWriteView(0, ROWS);
    all = SelectionVector.all(0, ROWS);
  }

  @TearDown(Level.Trial)
  public void close() {
    all.close();
    hashes.close();
    keys.close();
    state.close();
    scope.close();
  }

  @Benchmark
  public long hashBatch() {
    VectorHashFunctions.computeHash(PhysicalTypeId.INTERNAL_ID, keys, all, out, vector);
    return out.getLong(ROWS - 1);
  }
}
