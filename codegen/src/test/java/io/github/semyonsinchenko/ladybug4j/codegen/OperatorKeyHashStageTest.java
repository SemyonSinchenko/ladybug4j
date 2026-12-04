package io.github.semyonsinchenko.ladybug4j.codegen;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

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
import io.github.semyonsinchenko.ladybug4j.function.kernel.HashDefinitions;
import io.github.semyonsinchenko.ladybug4j.function.row.KeyShape;
import io.github.semyonsinchenko.ladybug4j.function.row.KeyType;
import io.github.semyonsinchenko.ladybug4j.processor.KeyHashSchema;
import io.github.semyonsinchenko.ladybug4j.processor.KeyHashStage;
import java.lang.classfile.ClassFile;
import java.lang.classfile.constantpool.ClassEntry;
import java.lang.classfile.constantpool.PoolEntry;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * Change 136 task 3.1, hash-table spec "Generated key hashes equal the key hash definition": the
 * generated key hash phase of every scalar key schema gives every selected tuple the hash the
 * interpreted hash path gives it - an unflat key through the vector hash kernel over the selection,
 * a flat key hashed once and combined - with nulls, over every selection form and sliced views.
 */
class OperatorKeyHashStageTest {

  private static final int ROWS = 97;
  private static final long SENTINEL = 0x5a5a5a5a5a5a5a5aL;

  private MemoryGovernor governor;
  private MemoryScope scope;
  private DataChunkState state;

  @BeforeEach
  void setUp() {
    governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());
    scope = MemoryScope.create("operator-hash", ScopeRole.WORKER);
    state = DataChunkState.create(128, governor, scope);
  }

  @AfterEach
  void tearDown() {
    state.close();
    scope.close();
  }

  @Test
  void everyScalarKeySchemaHashesAsTheInterpretedPath() {
    Random random = new Random(136);
    List<List<KeyType>> schemas = new ArrayList<>();
    for (KeyType type : KeyType.values()) {
      schemas.add(List.of(type));
      schemas.add(List.of(type, KeyType.INT64));
      schemas.add(List.of(KeyType.STRING, type, KeyType.INTERNAL_ID));
    }
    for (List<KeyType> schema : schemas) {
      KeyHashStage stage = compile(new OperatorStageIR(KeyHashSchema.Kind.GROUP_KEYS, schema));
      for (int flatMask = 0; flatMask < 1 << schema.size(); flatMask++) {
        for (SelectionForm form : SelectionForm.values()) {
          for (boolean sliced : new boolean[] {false, true}) {
            check(stage, schema, flatMask, form, sliced, random);
          }
        }
      }
    }
  }

  @Test
  void joinStagesHashInternalIdKeys() {
    Random random = new Random(1362);
    KeyHashStage build =
        compile(
            new OperatorStageIR(
                KeyHashSchema.Kind.JOIN_BUILD, List.of(KeyType.INTERNAL_ID, KeyType.INTERNAL_ID)));
    KeyHashStage probe =
        compile(new OperatorStageIR(KeyHashSchema.Kind.JOIN_PROBE, List.of(KeyType.INTERNAL_ID)));
    for (SelectionForm form : SelectionForm.values()) {
      check(build, List.of(KeyType.INTERNAL_ID, KeyType.INTERNAL_ID), 0b10, form, false, random);
      check(probe, List.of(KeyType.INTERNAL_ID), 0, form, true, random);
    }
  }

  /**
   * Query-specific-simd spec "Operator stage allocation": a warmed generated key hash allocates no
   * heap per batch - the frame and its arrays are reused, the key views borrowed.
   */
  @Test
  @Tag(AllocationBudget.TAG)
  void aWarmedKeyHashAllocatesNothingPerBatch() {
    Random random = new Random(1363);
    List<KeyType> schema = List.of(KeyType.STRING, KeyType.INT64, KeyType.INTERNAL_ID);
    KeyHashStage stage = compile(new OperatorStageIR(KeyHashSchema.Kind.GROUP_KEYS, schema));
    ValueVector[] vectors = new ValueVector[schema.size()];
    VectorView[] views = new VectorView[schema.size()];
    for (int k = 0; k < schema.size(); k++) {
      vectors[k] = vector(schema.get(k), random);
      views[k] = vectors[k].view();
    }
    int[] keyFlat = {-1, 7, -1};
    int[] tuples = positions(SelectionForm.BITMASK, ROWS, random);
    try (ValueVector hashes = hashVector()) {
      VectorView out = hashes.openWriteView(0, ROWS);
      AllocationBudget.assertAtMost(
          "generated key hash per batch",
          AllocationBudget.TOLERANCE_OBJECTS * AllocationBudget.OBJECT_BYTES,
          () -> stage.hashKeys(views, keyFlat, tuples, tuples.length, out));
    } finally {
      for (ValueVector vector : vectors) {
        vector.close();
      }
    }
  }

  /** Spec scenario "No copied bodies": every hash and combine is a definition call. */
  @Test
  void theClassReferencesOnlyDefinitionsAndRuntimeHelpers() {
    OperatorStageIR ir =
        new OperatorStageIR(
            KeyHashSchema.Kind.GROUP_KEYS,
            List.of(KeyType.STRING, KeyType.INTERVAL, KeyType.DOUBLE, KeyType.INTERNAL_ID));
    byte[] bytes = OperatorStageEmitter.emit(ir, "Stage_audit");
    List<String> classes = new ArrayList<>();
    for (PoolEntry entry : ClassFile.of().parse(bytes).constantPool()) {
      if (entry instanceof ClassEntry type) {
        classes.add(type.asInternalName());
      }
    }
    assertTrue(
        classes.contains("io/github/semyonsinchenko/ladybug4j/function/kernel/HashDefinitions"));
    assertTrue(
        classes.contains(
            "io/github/semyonsinchenko/ladybug4j/function/kernel/IntervalDefinitions"));
    for (String type : classes) {
      assertTrue(
          !type.contains("/processor/")
              && !type.contains("/storage/")
              && !type.contains("/vector/"),
          type);
    }
    StageCompiler.requireAdmittedConstantPool(bytes, StageBytecodeEmitter.PACKAGE + ".Stage_audit");
  }

  @Test
  void schemaAndKindSeparateCacheKeys() {
    CodegenOptions options = CodegenOptions.defaults();
    StageCacheKey int64 =
        StageCacheKey.of(
            new OperatorStageIR(KeyHashSchema.Kind.GROUP_KEYS, List.of(KeyType.INT64)), options);
    StageCacheKey uint64 =
        StageCacheKey.of(
            new OperatorStageIR(KeyHashSchema.Kind.GROUP_KEYS, List.of(KeyType.UINT64)), options);
    StageCacheKey id =
        StageCacheKey.of(
            new OperatorStageIR(KeyHashSchema.Kind.GROUP_KEYS, List.of(KeyType.INTERNAL_ID)),
            options);
    StageCacheKey build =
        StageCacheKey.of(
            new OperatorStageIR(KeyHashSchema.Kind.JOIN_BUILD, List.of(KeyType.INTERNAL_ID)),
            options);
    assertTrue(!int64.equals(uint64) && !id.equals(build));
    assertEquals(
        int64,
        StageCacheKey.of(
            new OperatorStageIR(KeyHashSchema.Kind.GROUP_KEYS, List.of(KeyType.INT64)), options));
  }

  private static KeyHashStage compile(OperatorStageIR ir) {
    StageCompiler.Outcome outcome =
        StageCompiler.compileOperator(ir, "Stage_hash" + Math.abs(ir.canonical().hashCode()), 8000);
    assertNull(outcome.failure(), () -> outcome.failure() + ": " + outcome.detail());
    assertNotNull(outcome.factory());
    return GeneratedKeyHashStage.create(outcome.factory().createOperator(), ir.keys().size());
  }

  private void check(
      KeyHashStage stage,
      List<KeyType> schema,
      int flatMask,
      SelectionForm form,
      boolean sliced,
      Random random) {
    int keys = schema.size();
    List<ValueVector> owned = new ArrayList<>();
    ValueVector[] vectors = new ValueVector[keys];
    VectorView[] views = new VectorView[keys];
    int[] keyFlat = new int[keys];
    int rows = sliced ? ROWS - 3 : ROWS;
    for (int k = 0; k < keys; k++) {
      ValueVector full = vector(schema.get(k), random);
      owned.add(full);
      ValueVector vector = full;
      if (sliced) {
        vector = full.slice(3, rows);
        owned.add(vector);
      }
      vectors[k] = vector;
      views[k] = vector.view();
      keyFlat[k] = (flatMask >> k & 1) != 0 ? random.nextInt(rows) : -1;
    }
    int[] positions = positions(form, rows, random);
    try (ValueVector expected = hashVector();
        ValueVector actual = hashVector();
        SelectionVector selection = TestVectors.selection(form, positions, rows, governor, scope)) {
      VectorView want = expected.openWriteView(0, rows);
      VectorView got = actual.openWriteView(0, rows);
      for (int row = 0; row < rows; row++) {
        want.setLong(row, SENTINEL);
        got.setLong(row, SENTINEL);
      }
      // The interpreted path of AggregateWorker.hashKeys and HashJoinBuild.hashKeys.
      for (int k = 0; k < keys; k++) {
        KeyShape shape = KeyShape.scalar(schema.get(k).physicalType());
        if (keyFlat[k] < 0) {
          if (k == 0) {
            VectorHashFunctions.computeHash(shape, null, vectors[k], selection, want);
          } else {
            VectorHashFunctions.combineHash(shape, null, vectors[k], selection, want);
          }
          continue;
        }
        long keyHash = VectorHashFunctions.hashAt(shape, null, views[k], keyFlat[k]);
        for (int tuple : positions) {
          want.setLong(
              tuple, k == 0 ? keyHash : HashDefinitions.combine(want.getLong(tuple), keyHash));
        }
      }
      stage.hashKeys(views, keyFlat, positions, positions.length, got);
      for (int row = 0; row < rows; row++) {
        assertEquals(
            want.getLong(row),
            got.getLong(row),
            () ->
                schema
                    + " flat="
                    + Integer.toBinaryString(flatMask)
                    + " "
                    + form
                    + " sliced="
                    + sliced
                    + " row");
      }
    } finally {
      for (int i = owned.size() - 1; i >= 0; i--) {
        owned.get(i).close();
      }
    }
  }

  private static int[] positions(SelectionForm form, int rows, Random random) {
    List<Integer> picked = new ArrayList<>();
    for (int row = 0; row < rows; row++) {
      if (form == SelectionForm.ALL || random.nextInt(3) != 0) {
        picked.add(row);
      }
    }
    return picked.stream().mapToInt(Integer::intValue).toArray();
  }

  private ValueVector hashVector() {
    return ValueVector.allocate(VectorLayout.fixedWidth(8, false), 128, state, governor, scope);
  }

  /** A vector of {@code ROWS} random values of {@code type}, with nulls where the type has them. */
  private ValueVector vector(KeyType type, Random random) {
    switch (type) {
      case BOOL -> {
        Boolean[] values = new Boolean[ROWS];
        for (int i = 0; i < ROWS; i++) {
          values[i] = random.nextInt(6) == 0 ? null : random.nextBoolean();
        }
        return TestVectors.bools(state, governor, scope, values);
      }
      case INT8, UINT8, INT16, UINT16, INT32, UINT32, INT64, UINT64 -> {
        int width = type.form().byteWidth();
        Long[] values = new Long[ROWS];
        for (int i = 0; i < ROWS; i++) {
          values[i] =
              random.nextInt(6) == 0 ? null : random.nextInt(4) == 0 ? -1L : random.nextLong();
        }
        return TestVectors.integers(state, governor, scope, width, values);
      }
      case FLOAT, DOUBLE -> {
        boolean isFloat = type == KeyType.FLOAT;
        ValueVector vector =
            ValueVector.allocate(
                VectorLayout.fixedWidth(isFloat ? 4 : 8, true), 128, state, governor, scope);
        double[] specials = {0.0, -0.0, Double.NaN, -Double.NaN, Double.POSITIVE_INFINITY, 1.5};
        for (int i = 0; i < ROWS; i++) {
          double value =
              random.nextInt(3) == 0
                  ? specials[random.nextInt(specials.length)]
                  : random.nextDouble() * 100;
          if (isFloat) {
            vector.setFloat(i, (float) value);
          } else {
            vector.setDouble(i, value);
          }
          if (random.nextInt(6) == 0) {
            vector.setNull(i);
          }
        }
        vector.setBaseAndCount(0, ROWS);
        return vector;
      }
      case INT128, UINT128, INTERVAL -> {
        ValueVector vector =
            ValueVector.allocate(VectorLayout.fixedWidth(16, true), 128, state, governor, scope);
        for (int i = 0; i < ROWS; i++) {
          long high = type == KeyType.INTERVAL ? random.nextInt(1000) : random.nextLong();
          vector.setInt128(i, random.nextLong(), high);
          if (random.nextInt(6) == 0) {
            vector.setNull(i);
          }
        }
        vector.setBaseAndCount(0, ROWS);
        return vector;
      }
      case STRING -> {
        String[] values = new String[ROWS];
        String[] pool = {"", "a", "Jamaica", "привет", "a much longer string than twelve bytes"};
        for (int i = 0; i < ROWS; i++) {
          values[i] =
              random.nextInt(6) == 0 ? null : pool[random.nextInt(pool.length)] + random.nextInt(5);
        }
        return TestVectors.utf8(state, governor, scope, utf8(values));
      }
      case INTERNAL_ID -> {
        long[] tables = new long[ROWS];
        long[] offsets = new long[ROWS];
        for (int i = 0; i < ROWS; i++) {
          tables[i] = random.nextInt(4);
          offsets[i] = random.nextInt(1_000_000);
        }
        return TestVectors.ids(state, governor, scope, tables, offsets);
      }
    }
    throw new AssertionError(type);
  }

  private static byte[][] utf8(String[] values) {
    byte[][] bytes = new byte[values.length][];
    for (int i = 0; i < values.length; i++) {
      bytes[i] = values[i] == null ? null : values[i].getBytes(StandardCharsets.UTF_8);
    }
    return bytes;
  }
}
