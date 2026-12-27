package io.github.semyonsinchenko.ladybug4j.codegen;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.contract.Types.PhysicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunkState;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorView;
import io.github.semyonsinchenko.ladybug4j.function.aggregate.AggregateEntries;
import io.github.semyonsinchenko.ladybug4j.function.aggregate.AggregateFunction;
import io.github.semyonsinchenko.ladybug4j.function.aggregate.AggregateKind;
import io.github.semyonsinchenko.ladybug4j.function.aggregate.AggregateOverflowException;
import io.github.semyonsinchenko.ladybug4j.function.aggregate.ByteStore;
import io.github.semyonsinchenko.ladybug4j.processor.aggregate.AggregateStage;
import io.github.semyonsinchenko.ladybug4j.processor.aggregate.AggregateStep;
import io.github.semyonsinchenko.ladybug4j.processor.aggregate.KeyHashSchema;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Hash-aggregate spec "Generated aggregate updates equal interpreted updates": a generated update
 * leaves, after every batch, the state bytes the interpreted per-area updates leave, for every
 * function and value type it generates, alone and all together in one stage, over three state
 * areas, repeated groups, nulls, an offset argument window and multiplicities 0, 1 and 3; it
 * reports the interpreted overflow; and it declines the schemas it does not generate.
 */
class AggregateUpdateStageTest {

  private static final int ROWS = 96;
  private static final int CAPACITY = 64;
  private static final int AREAS = 3;
  private static final int GROUPS = 40;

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

  private static final PhysicalTypeId[] TYPES = {
    PhysicalTypeId.INT8,
    PhysicalTypeId.INT16,
    PhysicalTypeId.INT32,
    PhysicalTypeId.INT64,
    PhysicalTypeId.UINT8,
    PhysicalTypeId.UINT16,
    PhysicalTypeId.UINT32,
    PhysicalTypeId.UINT64,
    PhysicalTypeId.INT128,
    PhysicalTypeId.UINT128,
    PhysicalTypeId.FLOAT,
    PhysicalTypeId.DOUBLE
  };

  private MemoryGovernor governor;
  private MemoryScope scope;
  private DataChunkState state;
  private Arena arena;

  @BeforeEach
  void setUp() {
    governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());
    scope = MemoryScope.create("aggregate-update", ScopeRole.WORKER);
    state = DataChunkState.create(ROWS + 8, governor, scope);
    arena = Arena.ofConfined();
  }

  @AfterEach
  void tearDown() {
    arena.close();
    state.close();
    scope.close();
  }

  /** One aggregate of a schema under test: its function and its argument type. */
  private record Agg(AggregateKind kind, PhysicalTypeId type) {}

  @Test
  void everyGeneratedFunctionAloneEqualsTheInterpretedState() {
    Random random = new Random(136);
    List<Agg> all = new ArrayList<>();
    all.add(new Agg(AggregateKind.COUNT_STAR, null));
    for (PhysicalTypeId type : TYPES) {
      for (AggregateKind kind :
          List.of(
              AggregateKind.COUNT,
              AggregateKind.SUM,
              AggregateKind.AVG,
              AggregateKind.MIN,
              AggregateKind.MAX)) {
        all.add(new Agg(kind, type));
      }
    }
    for (Agg agg : all) {
      check(List.of(agg), random);
    }
    check(all, random);
  }

  /**
   * An argument that is a factorized group outside the key group is reduced over its selected rows
   * for every tuple, leaving the state {@code AggregateFunction.updateAll} leaves tuple by tuple,
   * for every function and value type that reads an argument.
   */
  @Test
  void perTupleReductionsEqualTheInterpretedOneEntryUpdates() {
    Random random = new Random(1364);
    List<Agg> all = new ArrayList<>();
    for (PhysicalTypeId type : TYPES) {
      for (AggregateKind kind :
          List.of(
              AggregateKind.COUNT,
              AggregateKind.SUM,
              AggregateKind.AVG,
              AggregateKind.MIN,
              AggregateKind.MAX)) {
        all.add(new Agg(kind, type));
      }
    }
    for (Agg agg : all) {
      checkPerTuple(List.of(agg), random);
    }
    checkPerTuple(all, random);
  }

  private void checkPerTuple(List<Agg> schema, Random random) {
    long seed = random.nextLong();
    Setup interpreted = new Setup(schema, new Random(seed));
    Setup generated = new Setup(schema, new Random(seed));
    try {
      for (int batch = 0; batch < 6; batch++) {
        long multiplicity = new long[] {1, 3, 0, 1, 1, 3}[batch];
        interpreted.next(batch);
        generated.next(batch);
        interpreted.interpretedPerTuple(multiplicity);
        generated.generatedPerTuple(multiplicity);
        for (int area = 0; area < AREAS; area++) {
          assertArrayEquals(
              interpreted.regions[area].toArray(ValueLayout.JAVA_BYTE),
              generated.regions[area].toArray(ValueLayout.JAVA_BYTE),
              () -> schema + " per-tuple state differs");
        }
      }
    } finally {
      interpreted.close();
      generated.close();
    }
  }

  @Test
  void theInterpretedOverflowIsReported() {
    // An INT64 SUM whose state nears the INT128 limit, and a COUNT_STAR near the INT64 limit.
    List<Agg> schema =
        List.of(
            new Agg(AggregateKind.COUNT_STAR, null),
            new Agg(AggregateKind.SUM, PhysicalTypeId.INT64));
    Setup interpreted = new Setup(schema, new Random(1));
    Setup generated = new Setup(schema, new Random(1));
    long countAt = interpreted.functions.get(0).stateOffset(0) * (long) CAPACITY;
    for (Setup setup : List.of(interpreted, generated)) {
      setup.next(0);
      setup.entries.point(0, 0, 0);
      setup.regions[0].set(ValueLayout.JAVA_LONG_UNALIGNED, countAt, Long.MAX_VALUE);
    }
    try {
      AggregateOverflowException want =
          assertThrows(AggregateOverflowException.class, () -> interpreted.interpreted(3));
      AggregateOverflowException got =
          assertThrows(AggregateOverflowException.class, () -> generated.generated(3));
      assertEquals(want.getMessage(), got.getMessage());
    } finally {
      interpreted.close();
      generated.close();
    }
  }

  /**
   * Spec scenario "Overflow order": aggregate 0's count overflows at a later entry, aggregate 1's
   * sum at an earlier one of the same area; the interpreted updates run aggregate by aggregate, so
   * both paths report aggregate 0's count overflow, with its operands.
   */
  @Test
  void theFirstOverflowInAggregateOrderIsReported() {
    List<Agg> schema =
        List.of(
            new Agg(AggregateKind.COUNT_STAR, null),
            new Agg(AggregateKind.SUM, PhysicalTypeId.INT64));
    Setup interpreted = new Setup(schema, new Random(2));
    Setup generated = new Setup(schema, new Random(2));
    try {
      long countColumn = interpreted.functions.get(0).stateOffset(0) * (long) CAPACITY;
      long sumColumn = interpreted.functions.get(1).stateOffset(0) * (long) CAPACITY;
      for (Setup setup : List.of(interpreted, generated)) {
        setup.next(0);
        for (int t = 0; t < ROWS; t++) {
          setup.entries.point(t, 0, t % 2 == 0 ? 1 : 2);
        }
        // Entry row 1 (even tuples) holds a sum at the INT128 maximum; row 2 a count at INT64's.
        setup.regions[0].set(ValueLayout.JAVA_LONG_UNALIGNED, sumColumn + 16, -1L);
        setup.regions[0].set(ValueLayout.JAVA_LONG_UNALIGNED, sumColumn + 24, Long.MAX_VALUE);
        setup.regions[0].set(ValueLayout.JAVA_LONG_UNALIGNED, countColumn + 16, Long.MAX_VALUE);
        for (int t = 0; t < ROWS; t++) {
          setup.arguments[1].setLong(t, 1L);
          setup.arguments[1].setNonNull(t);
        }
      }
      AggregateOverflowException want =
          assertThrows(AggregateOverflowException.class, () -> interpreted.interpreted(1));
      AggregateOverflowException got =
          assertThrows(AggregateOverflowException.class, () -> generated.generated(1));
      assertEquals(want.getMessage(), got.getMessage());
      assertTrue(want.getMessage().startsWith("count overflow"), want::getMessage);
    } finally {
      interpreted.close();
      generated.close();
    }
  }

  /**
   * The interpreted updates run aggregate by aggregate: aggregate 1's sum overflowing in area 0
   * does not outrank aggregate 0's count overflowing only in area 2; and an AVG's count overflow in
   * area 0 outranks its sum overflow in area 1.
   */
  @Test
  void aLowerAggregateOutranksAnEarlierArea() {
    List<Agg> schema =
        List.of(
            new Agg(AggregateKind.COUNT_STAR, null),
            new Agg(AggregateKind.SUM, PhysicalTypeId.INT64),
            new Agg(AggregateKind.AVG, PhysicalTypeId.INT64));
    Setup interpreted = new Setup(schema, new Random(3));
    Setup generated = new Setup(schema, new Random(3));
    try {
      long count = interpreted.functions.get(0).stateOffset(0) * (long) CAPACITY;
      long sum = interpreted.functions.get(1).stateOffset(0) * (long) CAPACITY;
      for (Setup setup : List.of(interpreted, generated)) {
        setup.next(0);
        for (int t = 0; t < ROWS; t++) {
          setup.entries.point(t, t % 3, 5);
          setup.arguments[1].setLong(t, 1L);
          setup.arguments[1].setNonNull(t);
        }
        // Area 0: the SUM at the INT128 maximum; area 2: the COUNT_STAR at INT64's.
        setup.regions[0].set(ValueLayout.JAVA_LONG_UNALIGNED, sum + 5 * 16, -1L);
        setup.regions[0].set(ValueLayout.JAVA_LONG_UNALIGNED, sum + 5 * 16 + 8, Long.MAX_VALUE);
        setup.regions[2].set(ValueLayout.JAVA_LONG_UNALIGNED, count + 5 * 8, Long.MAX_VALUE);
      }
      AggregateOverflowException want =
          assertThrows(AggregateOverflowException.class, () -> interpreted.interpreted(1));
      AggregateOverflowException got =
          assertThrows(AggregateOverflowException.class, () -> generated.generated(1));
      assertEquals(want.getMessage(), got.getMessage());
      assertTrue(want.getMessage().startsWith("count overflow"), want::getMessage);
    } finally {
      interpreted.close();
      generated.close();
    }
  }

  /**
   * Kernel-emitter spec "No copied bodies": the update class calls the aggregate step and
   * comparison definitions and the state helpers; it names no aggregate-function, processor or
   * storage class.
   */
  @Test
  void theClassReferencesOnlyDefinitionsAndRuntimeHelpers() {
    io.github.semyonsinchenko.ladybug4j.function.row.KeyType int64 =
        io.github.semyonsinchenko.ladybug4j.function.row.KeyType.INT64;
    io.github.semyonsinchenko.ladybug4j.function.row.KeyType dbl =
        io.github.semyonsinchenko.ladybug4j.function.row.KeyType.DOUBLE;
    AggregateUpdateIR ir =
        new AggregateUpdateIR(
            List.of(
                new AggregateStep(AggregateKind.SUM, int64, 0, 16, false),
                new AggregateStep(AggregateKind.MAX, dbl, 17, 25, false),
                new AggregateStep(AggregateKind.COUNT, int64, 26, -1, false)));
    byte[] bytes = OperatorStageEmitter.emit(ir, "Stage_update_audit");
    List<String> classes = new java.util.ArrayList<>();
    for (java.lang.classfile.constantpool.PoolEntry entry :
        java.lang.classfile.ClassFile.of().parse(bytes).constantPool()) {
      if (entry instanceof java.lang.classfile.constantpool.ClassEntry type) {
        classes.add(type.asInternalName());
      }
    }
    String kernel = "io/github/semyonsinchenko/ladybug4j/function/kernel/";
    assertTrue(classes.contains(kernel + "AggregateDefinitions"), classes::toString);
    assertTrue(classes.contains(kernel + "ComparisonDefinitions"), classes::toString);
    for (String type : classes) {
      assertTrue(
          !type.contains("/processor/")
              && !type.contains("/storage/")
              && !type.contains("/function/aggregate/"),
          type);
    }
    StageCompiler.requireAdmittedConstantPool(
        bytes, StageBytecodeEmitter.PACKAGE + ".Stage_update_audit");
  }

  @Test
  void unsupportedSchemasDecline() {
    List<AggregateStep> strings =
        List.of(
            new AggregateStep(
                AggregateKind.MIN,
                io.github.semyonsinchenko.ladybug4j.function.row.KeyType.STRING,
                0,
                16,
                false));
    assertNotNull(AggregateUpdateIR.unsupported(strings));
    List<AggregateStep> onlyDistinct =
        List.of(new AggregateStep(AggregateKind.COUNT, null, 0, -1, true));
    assertNotNull(AggregateUpdateIR.unsupported(onlyDistinct));
  }

  private void check(List<Agg> schema, Random random) {
    long seed = random.nextLong();
    Setup interpreted = new Setup(schema, new Random(seed));
    Setup generated = new Setup(schema, new Random(seed));
    try {
      batches(schema, interpreted, generated);
    } finally {
      interpreted.close();
      generated.close();
    }
  }

  private static void batches(List<Agg> schema, Setup interpreted, Setup generated) {
    for (int batch = 0; batch < 6; batch++) {
      long multiplicity = new long[] {1, 3, 0, 1, 1, 3}[batch];
      interpreted.next(batch);
      generated.next(batch);
      interpreted.interpreted(multiplicity);
      generated.generated(multiplicity);
      for (int area = 0; area < AREAS; area++) {
        assertArrayEquals(
            interpreted.regions[area].toArray(ValueLayout.JAVA_BYTE),
            generated.regions[area].toArray(ValueLayout.JAVA_BYTE),
            () -> schema + " batch state differs");
      }
    }
  }

  /** One sink's worker side: state areas, entries, argument vectors, and the compiled stage. */
  private final class Setup {
    final List<Agg> schema;
    final List<AggregateFunction> functions = new ArrayList<>();
    final List<AggregateStep> steps = new ArrayList<>();
    final MemorySegment[] regions = new MemorySegment[AREAS];
    final AggregateEntries entries = new AggregateEntries(ROWS);
    final ValueVector[] arguments;
    final int[] positions = new int[ROWS];
    final Random random;
    AggregateStage stage;

    Setup(List<Agg> schema, Random random) {
      this.schema = schema;
      this.random = random;
      int offset = 0;
      for (Agg agg : schema) {
        AggregateFunction function = new AggregateFunction(agg.kind(), agg.type(), offset);
        functions.add(function);
        boolean two = agg.kind() != AggregateKind.COUNT_STAR && agg.kind() != AggregateKind.COUNT;
        steps.add(
            new AggregateStep(
                agg.kind(),
                function.valueType(),
                function.stateOffset(0),
                two ? function.stateOffset(1) : -1,
                false));
        offset += function.stateBytes();
      }
      for (int area = 0; area < AREAS; area++) {
        regions[area] = arena.allocate((long) CAPACITY * Math.max(offset, 1) + 64, 16);
        entries.defineSlot(area, regions[area], 0, CAPACITY, NO_STRINGS);
      }
      arguments = new ValueVector[schema.size()];
      for (int a = 0; a < schema.size(); a++) {
        if (schema.get(a).type() != null) {
          arguments[a] = vector(schema.get(a).type());
        }
      }
      // One group key, so the sink has an update part (an ungrouped sink updates generated only
      // when fused); the test drives the update alone, over its own entries.
      OperatorCompilation compilation =
          analyze(
              new KeyHashSchema(
                  0,
                  KeyHashSchema.Kind.GROUP_KEYS,
                  List.of(io.github.semyonsinchenko.ladybug4j.function.row.KeyType.INT64),
                  List.of(),
                  steps));
      compilation.compile(new StageCache(16), CodegenOptions.defaults());
      assertNull(compilation.failure, () -> compilation.failure + ": " + compilation.detail);
      stage = (AggregateStage) compilation.factory.create(null);
    }

    private ValueVector vector(PhysicalTypeId type) {
      int width =
          switch (type) {
            case INT8, UINT8 -> 1;
            case INT16, UINT16 -> 2;
            case INT32, UINT32, FLOAT -> 4;
            case INT128, UINT128 -> 16;
            default -> 8;
          };
      ValueVector vector =
          ValueVector.allocate(
              VectorLayout.fixedWidth(width, true), ROWS + 8, state, governor, scope);
      vector.setBaseAndCount(0, ROWS + 8);
      return vector;
    }

    /**
     * Fills the batch: values with nulls and extremes, an offset window, and re-pointed entries.
     */
    void next(int batch) {
      for (int a = 0; a < arguments.length; a++) {
        if (arguments[a] == null) {
          continue;
        }
        ValueVector vector = arguments[a];
        PhysicalTypeId type = schema.get(a).type();
        // A NaN sum's sign and payload are unspecified in Java (the JIT may commute an add), so the
        // sums get no NaN; MIN and MAX keep NaNs, whose stored form is canonical.
        boolean sum =
            schema.get(a).kind() == AggregateKind.SUM || schema.get(a).kind() == AggregateKind.AVG;
        for (int row = 0; row < ROWS + 8; row++) {
          long bits =
              random.nextInt(5) == 0
                  ? (random.nextBoolean() ? -1L : Long.MIN_VALUE)
                  : random.nextLong();
          switch (type) {
            case INT8, UINT8 -> vector.setByte(row, (byte) bits);
            case INT16, UINT16 -> vector.setShort(row, (short) bits);
            case INT32, UINT32 -> vector.setInt(row, (int) bits);
            case INT64, UINT64 -> vector.setLong(row, bits >> random.nextInt(40));
            case INT128, UINT128 -> vector.setInt128(row, bits, random.nextInt(2));
            case FLOAT -> vector.setFloat(row, (float) special(bits, sum));
            case DOUBLE -> vector.setDouble(row, special(bits, sum));
            default -> throw new AssertionError(type);
          }
          if (random.nextInt(7) == 0) {
            vector.setNull(row);
          } else {
            vector.setNonNull(row);
          }
        }
      }
      int window = batch % 2 == 0 ? 0 : 5;
      for (int t = 0; t < ROWS; t++) {
        positions[t] = t + window;
        entries.point(t, random.nextInt(AREAS), random.nextInt(GROUPS));
      }
    }

    private double special(long bits, boolean sum) {
      return switch ((int) (Math.floorMod(bits, 9L))) {
        case 0 -> sum ? 1e300 : Double.NaN;
        case 1 -> -0.0;
        case 2 -> 0.0;
        case 3 -> sum ? -1e-300 : Double.longBitsToDouble(0xfff8000000000001L);
        default -> (bits >> 20) / 7.0;
      };
    }

    void close() {
      for (ValueVector argument : arguments) {
        if (argument != null) {
          argument.close();
        }
      }
    }

    /** The tuples of a per-tuple batch, and the argument group's selected rows. */
    static final int TUPLES = 7;

    int[] selectedRows() {
      List<Integer> rows = new ArrayList<>();
      for (int row = 0; row < ROWS; row++) {
        if (row % 3 != 1) {
          rows.add(row + (row % 2));
        }
      }
      return rows.stream().distinct().sorted().mapToInt(Integer::intValue).toArray();
    }

    /** {@code AggregateWorker}'s interpreted factorized shape: updateAll per tuple. */
    void interpretedPerTuple(long multiplicity) {
      int[] rows = selectedRows();
      try (io.github.semyonsinchenko.ladybug4j.common.vector.SelectionVector selection =
          io.github.semyonsinchenko.ladybug4j.common.testing.TestVectors.selection(
              io.github.semyonsinchenko.ladybug4j.common.vector.SelectionForm.INDEXED,
              rows,
              ROWS + 8,
              governor,
              scope)) {
        for (int a = 0; a < functions.size(); a++) {
          for (int t = 0; t < TUPLES; t++) {
            functions
                .get(a)
                .updateAll(entries, t, arguments[a], selection, rows, rows.length, multiplicity);
          }
        }
      }
    }

    void generatedPerTuple(long multiplicity) {
      int[] rows = selectedRows();
      int n = functions.size();
      VectorView[] views = new VectorView[n];
      int[][] positions = new int[n][];
      boolean[] perTuple = new boolean[n];
      int[] selected = new int[n];
      long[] multiplicities = new long[n];
      for (int a = 0; a < n; a++) {
        views[a] = arguments[a].view();
        positions[a] = rows;
        perTuple[a] = true;
        selected[a] = rows.length;
        multiplicities[a] = multiplicity;
      }
      assertTrue(
          stage.update(entries, TUPLES, views, positions, perTuple, selected, multiplicities));
    }

    void interpreted(long multiplicity) {
      for (int a = 0; a < functions.size(); a++) {
        functions
            .get(a)
            .updateEach(
                entries,
                ROWS,
                arguments[a] == null ? null : arguments[a].view(),
                positions,
                multiplicity);
      }
    }

    void generated(long multiplicity) {
      VectorView[] views = new VectorView[functions.size()];
      int[][] rows = new int[functions.size()][];
      long[] multiplicities = new long[functions.size()];
      for (int a = 0; a < functions.size(); a++) {
        views[a] = arguments[a] == null ? null : arguments[a].view();
        rows[a] = positions;
        multiplicities[a] = multiplicity;
      }
      assertTrue(
          stage.update(
              entries,
              ROWS,
              views,
              rows,
              new boolean[functions.size()],
              new int[functions.size()],
              multiplicities));
    }
  }

  private static OperatorCompilation analyze(KeyHashSchema schema) {
    return OperatorCompilation.of(schema);
  }
}
