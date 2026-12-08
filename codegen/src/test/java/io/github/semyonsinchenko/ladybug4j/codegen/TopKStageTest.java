package io.github.semyonsinchenko.ladybug4j.codegen;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.testing.AllocationBudget;
import io.github.semyonsinchenko.ladybug4j.common.testing.TestVectors;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunkState;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorView;
import io.github.semyonsinchenko.ladybug4j.function.row.BooleanValues;
import io.github.semyonsinchenko.ladybug4j.function.row.FixedWidthValues;
import io.github.semyonsinchenko.ladybug4j.function.row.Utf8Values;
import io.github.semyonsinchenko.ladybug4j.function.row.ValueForm;
import io.github.semyonsinchenko.ladybug4j.processor.OrderKeySchema;
import io.github.semyonsinchenko.ladybug4j.processor.TopKStage;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * Change 136 task 6.1, order-by spec "Records equal the interpreted encoding": the generated top-k
 * stage writes, for one-, two- and three-key schemas over every order-key type, ascending,
 * descending and mixed, with nulls, ties, NaN, signed zeros and strings longer than the prefix,
 * exactly the records the interpreted value-form encoders write, and its leading-key pre-filter
 * keeps exactly the rows the interpreted pre-filter keeps.
 */
class TopKStageTest {

  private static final int ROWS = 97;
  private static final int CAPACITY = 128;

  /** One order-key type: its form and flags, and how a test vector of it is made. */
  private enum Type {
    BOOL(ValueForm.BOOLEAN, false, false, false),
    INT8(ValueForm.FIXED_1, false, false, false),
    UINT8(ValueForm.FIXED_1, true, false, false),
    INT16(ValueForm.FIXED_2, false, false, false),
    UINT16(ValueForm.FIXED_2, true, false, false),
    INT32(ValueForm.FIXED_4, false, false, false),
    UINT32(ValueForm.FIXED_4, true, false, false),
    FLOAT(ValueForm.FIXED_4, false, true, false),
    INT64(ValueForm.FIXED_8, false, false, false),
    UINT64(ValueForm.FIXED_8, true, false, false),
    DOUBLE(ValueForm.FIXED_8, false, true, false),
    INT128(ValueForm.FIXED_16, false, false, false),
    UINT128(ValueForm.FIXED_16, true, false, false),
    INTERVAL(ValueForm.FIXED_16, false, false, true),
    STRING(ValueForm.UTF8, false, false, false);

    final ValueForm form;
    final boolean unsigned;
    final boolean floating;
    final boolean interval;

    Type(ValueForm form, boolean unsigned, boolean floating, boolean interval) {
      this.form = form;
      this.unsigned = unsigned;
      this.floating = floating;
      this.interval = interval;
    }

    int bytes() {
      return switch (form) {
        case BOOLEAN, FIXED_1 -> 2;
        case FIXED_2 -> 3;
        case FIXED_4 -> 5;
        case FIXED_8 -> 9;
        case FIXED_16 -> 17;
        case UTF8 -> 14;
        case INTERNAL_ID, LIST, FIXED_LIST, STRUCT, DENSE_UNION -> throw new AssertionError(form);
      };
    }
  }

  private MemoryGovernor governor;
  private MemoryScope scope;
  private DataChunkState state;
  private Arena arena;

  @BeforeEach
  void setUp() {
    governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());
    scope = MemoryScope.create("top-k-stage", ScopeRole.WORKER);
    state = DataChunkState.create(CAPACITY, governor, scope);
    arena = Arena.ofConfined();
  }

  @AfterEach
  void tearDown() {
    arena.close();
    state.close();
    scope.close();
  }

  @Test
  void everySchemaEncodesAndPrefiltersAsTheInterpretedPath() {
    Random random = new Random(1361);
    List<List<Type>> schemas = new ArrayList<>();
    for (Type type : Type.values()) {
      schemas.add(List.of(type));
      schemas.add(List.of(type, Type.INT64));
      schemas.add(List.of(Type.STRING, type, Type.DOUBLE));
    }
    for (List<Type> schema : schemas) {
      for (int directions = 0; directions < 3; directions++) {
        boolean[] descending = new boolean[schema.size()];
        for (int k = 0; k < descending.length; k++) {
          descending[k] = directions == 1 || directions == 2 && k % 2 == 0;
        }
        check(schema, descending, random);
      }
    }
  }

  /**
   * Query-specific-simd spec "Operator stage allocation": a warmed generated encode and pre-filter
   * allocate no heap per batch.
   */
  @Test
  @Tag(AllocationBudget.TAG)
  void aWarmedTopKStageAllocatesNothingPerBatch() {
    Random random = new Random(1362);
    List<Type> schema = List.of(Type.DOUBLE, Type.STRING, Type.INT32);
    boolean[] descending = {false, true, false};
    OrderKeySchema keys = schema(schema, descending);
    TopKStage stage = compile(keys);
    ValueVector[] vectors = vectors(schema, random);
    VectorView[] views = views(vectors);
    int[] rows = positions(random);
    int[][] keyRows = {rows, rows, rows};
    MemorySegment records = arena.allocate((long) keys.recordBytes() * (rows.length + 1));
    int[] scratch = rows.clone();
    try {
      AllocationBudget.assertAtMost(
          "generated top-k encode and pre-filter per batch",
          AllocationBudget.TOLERANCE_OBJECTS * AllocationBudget.OBJECT_BYTES,
          () -> {
            stage.encode(views, keyRows, rows.length, records, 1);
            System.arraycopy(rows, 0, scratch, 0, rows.length);
            stage.keepFirstKeysAtMost(
                views[0], scratch, scratch.length, records, keys.keys().getFirst().offset());
          });
    } finally {
      close(vectors);
    }
  }

  /**
   * Kernel-emitter spec "No copied bodies": the top-k class normalizes through the order-key and
   * interval definitions and moves bytes through the runtime helpers; it names no processor,
   * storage or row-form class.
   */
  @Test
  void theClassReferencesOnlyDefinitionsAndRuntimeHelpers() {
    boolean[] descending = {true, false, true, false};
    TopKIR ir =
        TopKIR.of(
            schema(List.of(Type.DOUBLE, Type.INTERVAL, Type.STRING, Type.UINT16), descending));
    byte[] bytes = OperatorStageEmitter.emit(ir, "Stage_topk_audit");
    List<String> classes = new ArrayList<>();
    for (java.lang.classfile.constantpool.PoolEntry entry :
        java.lang.classfile.ClassFile.of().parse(bytes).constantPool()) {
      if (entry instanceof java.lang.classfile.constantpool.ClassEntry type) {
        classes.add(type.asInternalName());
      }
    }
    String kernel = "io/github/semyonsinchenko/ladybug4j/function/kernel/";
    org.junit.jupiter.api.Assertions.assertTrue(classes.contains(kernel + "OrderKeyDefinitions"));
    org.junit.jupiter.api.Assertions.assertTrue(classes.contains(kernel + "IntervalDefinitions"));
    for (String type : classes) {
      org.junit.jupiter.api.Assertions.assertTrue(
          !type.contains("/processor/") && !type.contains("/storage/") && !type.contains("/row/"),
          type);
    }
    StageCompiler.requireAdmittedConstantPool(
        bytes, StageBytecodeEmitter.PACKAGE + ".Stage_topk_audit");
  }

  private void check(List<Type> schema, boolean[] descending, Random random) {
    String where = schema + " descending " + Arrays.toString(descending);
    OrderKeySchema keys = schema(schema, descending);
    TopKStage stage = compile(keys);
    ValueVector[] vectors = vectors(schema, random);
    try {
      VectorView[] views = views(vectors);
      int[] rows = positions(random);
      int[][] keyRows = new int[schema.size()][];
      Arrays.fill(keyRows, rows);
      long first = 3;
      long size = (long) keys.recordBytes() * (first + rows.length);
      MemorySegment generated = arena.allocate(size);
      MemorySegment interpreted = arena.allocate(size);
      generated.fill((byte) 0x5a);
      interpreted.fill((byte) 0x5a);
      stage.encode(views, keyRows, rows.length, generated, first);
      for (int k = 0; k < schema.size(); k++) {
        interpretedEncode(
            schema.get(k),
            views[k],
            rows,
            interpreted,
            first * keys.recordBytes() + keys.keys().get(k).offset(),
            keys.recordBytes(),
            descending[k]);
      }
      assertEquals(-1L, interpreted.mismatch(generated), where);
      if (!keys.prefilter()) {
        return;
      }
      Type lead = schema.getFirst();
      for (int boundary = 0; boundary < rows.length; boundary += 7) {
        long boundaryAt = (first + boundary) * keys.recordBytes() + keys.keys().getFirst().offset();
        int[] kept = rows.clone();
        int[] expected = rows.clone();
        int count = stage.keepFirstKeysAtMost(views[0], kept, kept.length, interpreted, boundaryAt);
        int expectedCount =
            FixedWidthValues.keepOrderKeysAtMost(
                lead.form,
                lead.unsigned,
                lead.floating,
                views[0],
                expected,
                expected.length,
                interpreted,
                boundaryAt,
                descending[0]);
        assertEquals(expectedCount, count, where + " boundary " + boundary);
        assertEquals(
            Arrays.toString(Arrays.copyOf(expected, expectedCount)),
            Arrays.toString(Arrays.copyOf(kept, count)),
            where + " boundary " + boundary);
      }
    } finally {
      close(vectors);
    }
  }

  private static OrderKeySchema schema(List<Type> types, boolean[] descending) {
    List<OrderKeySchema.OrderKey> keys = new ArrayList<>();
    int offset = 0;
    for (int k = 0; k < types.size(); k++) {
      Type type = types.get(k);
      keys.add(
          new OrderKeySchema.OrderKey(
              type.form, type.unsigned, type.floating, type.interval, descending[k], offset));
      offset += type.bytes();
    }
    boolean prefilter = TopKIR.wordForm(types.getFirst().form);
    return new OrderKeySchema(0, keys, offset + 8, prefilter);
  }

  private static TopKStage compile(OrderKeySchema schema) {
    TopKIR ir = TopKIR.of(schema);
    StageCompiler.Outcome outcome =
        StageCompiler.compileOperator(ir, "Stage_topk" + Math.abs(ir.canonical().hashCode()), 8000);
    assertNull(outcome.failure(), () -> outcome.failure() + ": " + outcome.detail());
    assertNotNull(outcome.factory());
    return new GeneratedTopKStage(outcome.factory().createOperator(), ir);
  }

  private static void interpretedEncode(
      Type type,
      VectorView view,
      int[] rows,
      MemorySegment records,
      long at,
      long stride,
      boolean desc) {
    int count = rows.length;
    switch (type.form) {
      case BOOLEAN -> BooleanValues.encodeOrderKeys(view, rows, count, records, at, stride, desc);
      case UTF8 -> Utf8Values.encodeOrderKeys(view, rows, count, records, at, stride, desc);
      case FIXED_16 -> {
        if (type.interval) {
          FixedWidthValues.encodeIntervalOrderKeys(view, rows, count, records, at, stride, desc);
        } else {
          FixedWidthValues.encodeOrderKeys(
              type.form, type.unsigned, view, rows, count, records, at, stride, desc);
        }
      }
      case FIXED_1, FIXED_2, FIXED_4, FIXED_8 -> {
        if (type.floating) {
          FixedWidthValues.encodeFloatingOrderKeys(
              type.form, view, rows, count, records, at, stride, desc);
        } else {
          FixedWidthValues.encodeOrderKeys(
              type.form, type.unsigned, view, rows, count, records, at, stride, desc);
        }
      }
      case INTERNAL_ID, LIST, FIXED_LIST, STRUCT, DENSE_UNION -> throw new AssertionError(type);
    }
  }

  /** A random subset of the rows, ascending, so values repeat and tie across it. */
  private static int[] positions(Random random) {
    int[] rows = new int[ROWS];
    int count = 0;
    for (int row = 0; row < ROWS; row++) {
      if (random.nextInt(4) != 0) {
        rows[count++] = row;
      }
    }
    return Arrays.copyOf(rows, count);
  }

  private ValueVector[] vectors(List<Type> schema, Random random) {
    ValueVector[] vectors = new ValueVector[schema.size()];
    try {
      for (int k = 0; k < vectors.length; k++) {
        vectors[k] = vector(schema.get(k), random);
      }
    } catch (RuntimeException | Error failure) {
      close(vectors);
      throw failure;
    }
    return vectors;
  }

  private static VectorView[] views(ValueVector[] vectors) {
    VectorView[] views = new VectorView[vectors.length];
    for (int k = 0; k < vectors.length; k++) {
      views[k] = vectors[k].view();
    }
    return views;
  }

  private static void close(ValueVector[] vectors) {
    for (ValueVector vector : vectors) {
      if (vector != null) {
        vector.close();
      }
    }
  }

  private ValueVector vector(Type type, Random random) {
    switch (type.form) {
      case BOOLEAN -> {
        Boolean[] values = new Boolean[ROWS];
        for (int i = 0; i < ROWS; i++) {
          values[i] = random.nextInt(6) == 0 ? null : random.nextBoolean();
        }
        return TestVectors.bools(state, governor, scope, values);
      }
      case UTF8 -> {
        String[] pool = {"", "a", "a\0", "Jamaica", "привет", "a string longer than twelve"};
        byte[][] values = new byte[ROWS][];
        for (int i = 0; i < ROWS; i++) {
          values[i] =
              random.nextInt(6) == 0
                  ? null
                  : (pool[random.nextInt(pool.length)] + random.nextInt(3))
                      .getBytes(StandardCharsets.UTF_8);
        }
        return TestVectors.utf8(state, governor, scope, values);
      }
      case FIXED_1, FIXED_2, FIXED_4, FIXED_8, FIXED_16 -> {}
      case INTERNAL_ID, LIST, FIXED_LIST, STRUCT, DENSE_UNION -> throw new AssertionError(type);
    }
    int width = FixedWidthValues.fixedWidth(type.form);
    long[] integers = {0, -1, 1, Long.MIN_VALUE, Long.MAX_VALUE, 7};
    if (!type.floating && width < 16) {
      Long[] values = new Long[ROWS];
      for (int i = 0; i < ROWS; i++) {
        values[i] =
            random.nextInt(6) == 0
                ? null
                : random.nextInt(2) == 0 ? integers[random.nextInt(6)] : random.nextLong();
      }
      return TestVectors.integers(state, governor, scope, width, values);
    }
    ValueVector vector =
        ValueVector.allocate(
            VectorLayout.fixedWidth(width, true), CAPACITY, state, governor, scope);
    double[] specials = {0.0, -0.0, Double.NaN, -Double.NaN, Double.NEGATIVE_INFINITY, 1.5};
    for (int i = 0; i < ROWS; i++) {
      if (type.floating) {
        double value =
            random.nextInt(2) == 0
                ? specials[random.nextInt(specials.length)]
                : random.nextDouble() * 200 - 100;
        if (width == 4) {
          vector.setFloat(i, (float) value);
        } else {
          vector.setDouble(i, value);
        }
      } else {
        long high = type.interval ? random.nextInt(1000) : integers[random.nextInt(6)];
        vector.setInt128(i, random.nextInt(3) == 0 ? 0 : random.nextLong(), high);
      }
      if (random.nextInt(6) == 0) {
        vector.setNull(i);
      }
    }
    vector.setBaseAndCount(0, ROWS);
    return vector;
  }
}
