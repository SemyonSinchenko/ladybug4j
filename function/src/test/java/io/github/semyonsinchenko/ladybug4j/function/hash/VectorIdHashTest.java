package io.github.semyonsinchenko.ladybug4j.function.hash;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.compat.InternalId;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.testing.AllocationBudget;
import io.github.semyonsinchenko.ladybug4j.common.testing.TestVectors;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunkState;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionForm;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorView;
import io.github.semyonsinchenko.ladybug4j.function.row.KeyType;
import io.github.semyonsinchenko.ladybug4j.function.string.StringKernelPolicy;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * The vector internal-ID hash path equals the scalar native hash (design D13): every selection
 * form, densities on both sides of the vector threshold, tails, sliced windows, one and several
 * table IDs, and nulls, which take the scalar path. Unselected rows are never written.
 */
class VectorIdHashTest {

  private static final int CAPACITY = 2048;
  private static final long SENTINEL = 0x5a5a5a5a5a5a5a5aL;

  private MemoryGovernor governor;
  private MemoryScope scope;
  private DataChunkState state;

  @BeforeEach
  void setUp() {
    governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());
    scope = MemoryScope.create("id-hash", ScopeRole.WORKER);
    state = DataChunkState.create(CAPACITY, governor, scope);
  }

  @AfterEach
  void tearDown() {
    state.close();
    scope.close();
  }

  private ValueVector ids(Random random, int rows, int tables, boolean nulls) {
    long[] tableIds = new long[rows];
    long[] offsets = new long[rows];
    for (int row = 0; row < rows; row++) {
      tableIds[row] = tables == 1 ? 7 : random.nextInt(tables);
      offsets[row] = random.nextBoolean() ? random.nextLong() : random.nextInt(1000);
    }
    if (!nulls) {
      return TestVectors.ids(state, governor, scope, tableIds, offsets);
    }
    ValueVector vector =
        ValueVector.allocate(VectorLayout.internalId(true), CAPACITY, state, governor, scope);
    vector.setBaseAndCount(0, rows);
    for (int row = 0; row < rows; row++) {
      if (random.nextInt(10) == 0) {
        vector.setNull(row);
      } else {
        vector.setId(row, new InternalId(tableIds[row], offsets[row]));
      }
    }
    return vector;
  }

  private static int[] positions(Random random, SelectionForm form, int rows, int percent) {
    List<Integer> chosen = new ArrayList<>();
    if (form == SelectionForm.ALL) {
      int start = rows > 3 ? random.nextInt(3) : 0;
      for (int row = start; row < rows; row++) {
        chosen.add(row);
      }
    } else {
      for (int row = 0; row < rows; row++) {
        if (random.nextInt(100) < percent) {
          chosen.add(row);
        }
      }
    }
    return chosen.stream().mapToInt(Integer::intValue).toArray();
  }

  private long[] hash(ValueVector keys, SelectionVector selection, boolean vector, int rows) {
    try (ValueVector hashes =
        ValueVector.allocate(VectorLayout.fixedWidth(8, false), CAPACITY, state, governor, scope)) {
      VectorView out = hashes.openWriteView(0, rows);
      for (int row = 0; row < rows; row++) {
        out.setLong(row, SENTINEL);
      }
      VectorHashFunctions.computeHash(KeyType.INTERNAL_ID, keys, selection, out, vector);
      long[] values = new long[rows];
      for (int row = 0; row < rows; row++) {
        values[row] = out.getLong(row);
      }
      return values;
    }
  }

  @Test
  void theVectorPathEqualsTheScalarHashOnEveryShape() {
    Random random = new Random(13);
    int checked = 0;
    for (int rows : new int[] {0, 1, 3, 4, 63, 64, 65, 129, 2047, 2048}) {
      for (int tables : new int[] {1, 3}) {
        for (boolean nulls : new boolean[] {false, true}) {
          for (int base : new int[] {0, 5}) {
            if (base + rows > CAPACITY) {
              continue;
            }
            ValueVector parent = ids(random, base + rows, tables, nulls);
            ValueVector keys = base == 0 ? parent : parent.slice(base, rows);
            for (SelectionForm form : SelectionForm.values()) {
              for (int percent : new int[] {10, 60, 100}) {
                int[] positions = positions(random, form, rows, percent);
                try (SelectionVector selection =
                    TestVectors.selection(form, positions, rows, governor, scope)) {
                  long[] scalar = hash(keys, selection, false, rows);
                  long[] vector = hash(keys, selection, true, rows);
                  for (int row = 0; row < rows; row++) {
                    assertEquals(
                        scalar[row],
                        vector[row],
                        rows
                            + " rows, "
                            + tables
                            + " tables, nulls "
                            + nulls
                            + ", base "
                            + base
                            + ", "
                            + form
                            + " "
                            + percent
                            + "%, row "
                            + row);
                  }
                  int selected = 0;
                  for (int row = 0; row < rows; row++) {
                    selected += vector[row] == SENTINEL ? 0 : 1;
                  }
                  assertTrue(selected <= positions.length, "unselected rows are not written");
                  checked++;
                }
              }
            }
            if (keys != parent) {
              keys.close();
            }
            parent.close();
          }
        }
      }
    }
    assertTrue(checked > 500, checked + " shapes");
  }

  /**
   * The vector path allocates a per-call constant: the key view shell and the broadcast vectors the
   * JIT hoists out of the loops. Nothing is allocated per row.
   */
  @Tag("allocation")
  @Test
  void theVectorPathAllocatesAPerCallConstantAndNothingPerRow() {
    long few = vectorBytes(256);
    long many = vectorBytes(CAPACITY);
    assertTrue(many <= 512, many + " bytes per call");
    // Eight times the rows allocate no more: nothing is allocated per row.
    assertTrue(many <= few + 64, few + " bytes for 256 rows, " + many + " for 2048");
  }

  private long vectorBytes(int rows) {
    ValueVector keys = ids(new Random(1), rows, 3, false);
    try (ValueVector hashes =
            ValueVector.allocate(
                VectorLayout.fixedWidth(8, false), CAPACITY, state, governor, scope);
        SelectionVector all = SelectionVector.all(0, rows)) {
      VectorView out = hashes.openWriteView(0, rows);
      return AllocationBudget.bytesPerIteration(
          AllocationBudget.DEFAULT_WARMUP,
          500,
          () -> VectorHashFunctions.computeHash(KeyType.INTERNAL_ID, keys, all, out, true));
    } finally {
      keys.close();
    }
  }

  /** The vector path is on by default only on the measured machine (design D13, D14). */
  @Test
  void theDefaultFollowsTheMeasuredMachineOnly() {
    StringKernelPolicy.MachineFacts measured = VectorHashFunctions.VECTOR_ID_HASH_MEASURED;
    assertTrue(VectorHashFunctions.vectorIdHashMeasured(measured));
    for (int bits : new int[] {128, 512}) {
      assertFalse(
          VectorHashFunctions.vectorIdHashMeasured(
              new StringKernelPolicy.MachineFacts(measured.cpu(), measured.jdkFeature(), bits)),
          bits + "-bit species have no measurement");
    }
    assertFalse(
        VectorHashFunctions.vectorIdHashMeasured(
            new StringKernelPolicy.MachineFacts("aarch64-linux", measured.jdkFeature(), 256)));
    assertFalse(
        VectorHashFunctions.vectorIdHashMeasured(
            new StringKernelPolicy.MachineFacts(measured.cpu(), 21, 256)));
    StringKernelPolicy.MachineFacts running =
        new StringKernelPolicy.MachineFacts(
            StringKernelPolicy.currentMachineFacts().cpu(),
            Runtime.version().feature(),
            jdk.incubator.vector.LongVector.SPECIES_PREFERRED.vectorBitSize());
    assertEquals(
        VectorHashFunctions.vectorIdHashMeasured(running),
        VectorHashFunctions.VECTOR_ID_HASH_DEFAULT);
  }
}
