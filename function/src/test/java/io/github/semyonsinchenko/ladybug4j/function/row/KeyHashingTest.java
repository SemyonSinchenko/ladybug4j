package io.github.semyonsinchenko.ladybug4j.function.row;

import static org.junit.jupiter.api.Assertions.assertEquals;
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
import io.github.semyonsinchenko.ladybug4j.function.hash.VectorHashFunctions;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * {@link KeyHashing#hashAt} is the one scalar "hash the value at this position" dispatch: it equals
 * the vector kernel at every selected position for every key type, with nulls, and allocates
 * nothing in a steady-state loop.
 */
class KeyHashingTest {

  private static final int ROWS = 67;

  private MemoryGovernor governor;
  private MemoryScope scope;
  private DataChunkState state;

  @BeforeEach
  void setUp() {
    governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());
    scope = MemoryScope.create("key-hashing", ScopeRole.WORKER);
    state = DataChunkState.create(ROWS, governor, scope);
  }

  @AfterEach
  void tearDown() {
    state.close();
    scope.close();
  }

  @Test
  @Timeout(120)
  void scalarHashEqualsTheVectorKernelForEveryTypeAndSelection() {
    for (KeyType type : KeyType.values()) {
      try (ValueVector keys = vector(type)) {
        SelectionForm[] forms = SelectionForm.values();
        int[][] positions = {
          range(ROWS), evens(ROWS), everyThird(ROWS),
        };
        for (int f = 0; f < forms.length; f++) {
          try (SelectionVector selection =
                  TestVectors.selection(forms[f], positions[f], ROWS, governor, scope);
              ValueVector hashes =
                  ValueVector.allocate(
                      VectorLayout.fixedWidth(8, false), ROWS, state, governor, scope)) {
            VectorView out = hashes.openWriteView(0, ROWS);
            VectorHashFunctions.computeHash(type, keys, selection, out);
            VectorView key = keys.view();
            for (int row : positions[f]) {
              assertEquals(
                  KeyHashing.hashAt(type, key, row),
                  out.getLong(row),
                  type + " " + forms[f] + " row " + row);
            }
          }
        }
      }
    }
  }

  @Tag("allocation")
  @Test
  @Timeout(120)
  void aSteadyStateHashLoopAllocatesNothing() {
    long[] sum = new long[1];
    for (KeyType type : KeyType.values()) {
      try (ValueVector keys = vector(type)) {
        VectorView view = keys.view();
        AllocationBudget.assertAtMost(
            type + " scalar hash loop",
            0,
            () -> {
              long total = 0;
              for (int row = 0; row < ROWS; row++) {
                total += KeyHashing.hashAt(type, view, row);
              }
              sum[0] = total;
            });
      }
    }
    assertTrue(sum[0] != 0, "the steady-state loop must hash something");
  }

  private ValueVector vector(KeyType type) {
    VectorLayout layout =
        switch (type.form()) {
          case BOOLEAN -> VectorLayout.booleanLayout(true);
          case FIXED_1 -> VectorLayout.fixedWidth(1, true);
          case FIXED_2 -> VectorLayout.fixedWidth(2, true);
          case FIXED_4 -> VectorLayout.fixedWidth(4, true);
          case FIXED_8 -> VectorLayout.fixedWidth(8, true);
          case FIXED_16 -> VectorLayout.fixedWidth(16, true);
          case UTF8 -> VectorLayout.utf8(true);
          case INTERNAL_ID -> VectorLayout.internalId(true);
          case LIST, FIXED_LIST, STRUCT, DENSE_UNION ->
              throw new AssertionError("scalar key types have scalar forms");
        };
    ValueVector vector = ValueVector.allocate(layout, ROWS, state, governor, scope);
    for (int row = 0; row < ROWS; row++) {
      if (row % 11 == 5) {
        if (type == KeyType.STRING) {
          vector.appendUtf8(row, new byte[0]);
        }
        vector.setNull(row);
        continue;
      }
      switch (type) {
        case BOOL -> vector.setBoolean(row, row % 2 == 0);
        case INT8 -> vector.setByte(row, (byte) (row * 3 - 70));
        case INT16 -> vector.setShort(row, (short) (row * 31 - 700));
        case INT32 -> vector.setInt(row, row * 100_003 - 3_000_000);
        case INT64 -> vector.setLong(row, row * 1_000_000_007L - 7);
        case UINT8 -> vector.setByte(row, (byte) (row * 7));
        case UINT16 -> vector.setShort(row, (short) (row * 257 + 1));
        case UINT32 -> vector.setInt(row, row * 65_537 + 3);
        case UINT64 -> vector.setLong(row, Long.MIN_VALUE + row * 1_000_003L);
        case FLOAT -> vector.setFloat(row, row * 0.5f - 3.25f);
        case DOUBLE -> vector.setDouble(row, row * 0.25 - 1.5);
        case STRING -> vector.appendUtf8(row, ("s" + row).getBytes(StandardCharsets.UTF_8));
        case INTERNAL_ID -> vector.setId(row, new InternalId(row % 3, row * 7L));
      }
    }
    vector.setBaseAndCount(0, ROWS);
    return vector;
  }

  private static int[] range(int count) {
    int[] out = new int[count];
    for (int i = 0; i < count; i++) {
      out[i] = i;
    }
    return out;
  }

  private static int[] evens(int count) {
    int[] out = new int[(count + 1) / 2];
    for (int i = 0; i < out.length; i++) {
      out[i] = i * 2;
    }
    return out;
  }

  private static int[] everyThird(int count) {
    int[] out = new int[(count + 2) / 3];
    for (int i = 0; i < out.length; i++) {
      out[i] = i * 3;
    }
    return out;
  }
}
