package io.github.semyonsinchenko.ladybug4j.expression;

import static io.github.semyonsinchenko.ladybug4j.expression.Descriptions.source;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.compat.InternalId;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.PhysicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.testing.AllocationBudget;
import io.github.semyonsinchenko.ladybug4j.common.testing.NestedTestValues;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType.StructField;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionForm;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.function.FunctionRegistry;
import io.github.semyonsinchenko.ladybug4j.function.KernelDescriptors;
import io.github.semyonsinchenko.ladybug4j.function.ScalarImplementation;
import io.github.semyonsinchenko.ladybug4j.function.string.Utf8Constant;
import io.github.semyonsinchenko.ladybug4j.function.string.Utf8ConstantPool;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Change 113, design D4: the node/rel pattern evaluator assembles a value from its field children
 * through {@code PATTERN_PACK}, null exactly where {@code _ID} is null, with flat children
 * broadcast; {@code LABEL} reads the table-indexed label list. Expected values are hand-derived.
 */
@Timeout(300)
class PatternEvaluatorTest {

  private static final Utf8ConstantPool POOL = new Utf8ConstantPool();
  private static final LogicalType INT32 = LogicalType.of(LogicalTypeId.INT32);
  private static final LogicalType TAGS = LogicalType.list(LogicalType.STRING);
  private static final LogicalType NODE =
      LogicalType.node(
          List.of(
              new StructField("_ID", LogicalType.INTERNAL_ID),
              new StructField("_LABEL", LogicalType.STRING),
              new StructField("name", LogicalType.STRING),
              new StructField("age", LogicalType.INT64),
              new StructField("score", INT32),
              new StructField("tags", TAGS)));
  private static final LogicalType REL =
      LogicalType.rel(
          List.of(
              new StructField("_SRC", LogicalType.INTERNAL_ID),
              new StructField("_DST", LogicalType.INTERNAL_ID),
              new StructField("_LABEL", LogicalType.STRING),
              new StructField("_ID", LogicalType.INTERNAL_ID),
              new StructField("w", LogicalType.INT64)));

  private static ExpressionDescription.Reference ref(LogicalType type, int chunk, int slot) {
    return new ExpressionDescription.Reference(type, new DataPos(chunk, slot), source("c" + slot));
  }

  private static ExpressionDescription.Literal label(String text) {
    return new ExpressionDescription.Literal(LogicalType.STRING, POOL.encode(text), source(text));
  }

  private static ExpressionDescription.Function pattern(
      LogicalType type, ExpressionDescription... children) {
    return new ExpressionDescription.Function(
        FunctionRegistry.PATTERN_PACK,
        KernelDescriptors.lookup(ScalarImplementation.PATTERN_PACK, List.of(PhysicalTypeId.ANY))
            .orElseThrow(),
        List.of(children),
        type,
        source("value"));
  }

  private static void add(Batch batch, int chunk, LogicalType type, List<Object> values) {
    if (type.id() == LogicalTypeId.INTERNAL_ID) {
      // A nullable internal-ID column, so a row can hold a null _ID.
      ValueVector ids =
          ValueVector.allocate(
              VectorLayout.internalId(true),
              values.size(),
              batch.chunk(chunk).state(),
              batch.governor,
              batch.scope,
              0);
      NestedTestValues.write(ids, values);
      batch.add(chunk, ids);
      return;
    }
    batch.add(
        chunk,
        NestedTestValues.vector(
            type, values, batch.chunk(chunk).state(), batch.governor, batch.scope));
  }

  private static List<Object> read(ValueVector vector, int[] positions) {
    List<Object> out = new ArrayList<>();
    for (int position : positions) {
      out.add(NestedTestValues.read(vector.view(), position));
    }
    return out;
  }

  /** A node chunk: _ID with a null row, name with nulls, an all-null age, INT32 and LIST fields. */
  private static Batch nodes(int rows) {
    Batch batch = new Batch();
    int chunk = batch.addChunk(rows);
    List<Object> ids = new ArrayList<>();
    List<Object> names = new ArrayList<>();
    List<Object> ages = new ArrayList<>();
    List<Object> scores = new ArrayList<>();
    List<Object> tags = new ArrayList<>();
    for (int r = 0; r < rows; r++) {
      ids.add(r == 3 ? null : new InternalId(0, r));
      names.add(r % 2 == 0 ? null : "n" + r);
      ages.add(null);
      scores.add(r % 5 == 1 ? null : r);
      tags.add(r % 4 == 2 ? null : NestedTestValues.list("t" + r, r % 3 == 0 ? null : "u"));
    }
    add(batch, chunk, LogicalType.INTERNAL_ID, ids);
    add(batch, chunk, LogicalType.STRING, names);
    add(batch, chunk, LogicalType.INT64, ages);
    add(batch, chunk, INT32, scores);
    add(batch, chunk, TAGS, tags);
    return batch;
  }

  private static final LogicalType REL_VALUES =
      LogicalType.rel(
          List.of(
              new StructField("_SRC", LogicalType.INTERNAL_ID),
              new StructField("_DST", LogicalType.INTERNAL_ID),
              new StructField("_LABEL", LogicalType.STRING),
              new StructField("_ID", LogicalType.INTERNAL_ID),
              new StructField("name", LogicalType.STRING),
              new StructField("score", INT32),
              new StructField("tags", TAGS)));

  /**
   * A flat bound chunk 0 (row 2 selected) and an unflat neighbor chunk 1 of {@code rows} rows: dst,
   * _ID with a null row 3, and STRING, INT32 and LIST properties with nulls.
   */
  private static Batch rels(int rows) {
    Batch batch = new Batch();
    int bound = batch.addChunk(4);
    add(
        batch,
        bound,
        LogicalType.INTERNAL_ID,
        List.of(
            new InternalId(0, 10),
            new InternalId(0, 11),
            new InternalId(0, 12),
            new InternalId(0, 13)));
    batch.chunk(bound).setFlatSingleValue(2);
    int nbr = batch.addChunk(rows);
    List<Object> dst = new ArrayList<>();
    List<Object> ids = new ArrayList<>();
    List<Object> names = new ArrayList<>();
    List<Object> scores = new ArrayList<>();
    List<Object> tags = new ArrayList<>();
    for (int r = 0; r < rows; r++) {
      dst.add(new InternalId(1, 100 + r));
      ids.add(r == 3 ? null : new InternalId(2, 50 + r));
      names.add(r % 2 == 0 ? null : "r" + r);
      scores.add(r % 5 == 1 ? null : -r);
      tags.add(r % 4 == 2 ? null : NestedTestValues.list("x" + r, r % 3 == 0 ? null : "y"));
    }
    add(batch, nbr, LogicalType.INTERNAL_ID, dst);
    add(batch, nbr, LogicalType.INTERNAL_ID, ids);
    add(batch, nbr, LogicalType.STRING, names);
    add(batch, nbr, INT32, scores);
    add(batch, nbr, TAGS, tags);
    return batch;
  }

  private static ExpressionDescription relValue() {
    return pattern(
        REL_VALUES,
        ref(LogicalType.INTERNAL_ID, 0, 0),
        ref(LogicalType.INTERNAL_ID, 1, 0),
        label("KNOWS"),
        ref(LogicalType.INTERNAL_ID, 1, 1),
        ref(LogicalType.STRING, 1, 2),
        ref(INT32, 1, 3),
        ref(TAGS, 1, 4));
  }

  private static Object expectedRel(int r) {
    if (r == 3) {
      return null;
    }
    return NestedTestValues.struct(
        new InternalId(0, 12),
        new InternalId(1, 100 + r),
        "KNOWS",
        new InternalId(2, 50 + r),
        r % 2 == 0 ? null : "r" + r,
        r % 5 == 1 ? null : -r,
        r % 4 == 2 ? null : NestedTestValues.list("x" + r, r % 3 == 0 ? null : "y"));
  }

  private static ExpressionDescription nodeValue() {
    return pattern(
        NODE,
        ref(LogicalType.INTERNAL_ID, 0, 0),
        label("P"),
        ref(LogicalType.STRING, 0, 1),
        ref(LogicalType.INT64, 0, 2),
        ref(INT32, 0, 3),
        ref(TAGS, 0, 4));
  }

  private static Object expectedNode(int r) {
    if (r == 3) {
      return null;
    }
    return NestedTestValues.struct(
        new InternalId(0, r),
        "P",
        r % 2 == 0 ? null : "n" + r,
        null,
        r % 5 == 1 ? null : r,
        r % 4 == 2 ? null : NestedTestValues.list("t" + r, r % 3 == 0 ? null : "u"));
  }

  @Test
  void aNodeValueKeepsNullPropertiesAsNullFields() {
    int rows = 9;
    for (SelectionForm form :
        List.of(SelectionForm.ALL, SelectionForm.INDEXED, SelectionForm.BITMASK)) {
      int[] positions = form == SelectionForm.ALL ? new int[] {0, 1, 2, 3, 4, 5, 6, 7, 8} : null;
      if (positions == null) {
        positions = new int[] {1, 2, 3, 6, 8};
      }
      try (Batch batch = nodes(rows)) {
        batch.select(0, form, positions, rows);
        ExpressionEvaluator evaluator = batch.evaluator(nodeValue());
        assertEquals(EvaluatorFamily.NODE_REL, nodeValue().family());
        evaluator.evaluate();
        List<Object> expected = new ArrayList<>();
        for (int position : positions) {
          expected.add(expectedNode(position));
        }
        assertEquals(expected, read(evaluator.resultVector(), positions), form.name());
      }
    }
  }

  @Test
  void scanOnlyFieldsOverInputsSlicedAtANonzeroBase() {
    LogicalType doubles = LogicalType.of(LogicalTypeId.DOUBLE);
    LogicalType floats = LogicalType.of(LogicalTypeId.FLOAT);
    LogicalType type =
        LogicalType.node(
            List.of(
                new StructField("_ID", LogicalType.INTERNAL_ID),
                new StructField("_LABEL", LogicalType.STRING),
                new StructField("d", doubles),
                new StructField("f", floats)));
    int rows = 8;
    int base = 3;
    try (Batch batch = new Batch()) {
      int chunk = batch.addChunk(rows);
      List<Object> ids = new ArrayList<>();
      List<Object> ds = new ArrayList<>();
      List<Object> fs = new ArrayList<>();
      for (int r = 0; r < rows; r++) {
        ids.add(new InternalId(1, r));
        ds.add(r % 3 == 0 ? null : r + 0.5);
        fs.add(r % 4 == 1 ? null : r * 0.25f);
      }
      add(batch, chunk, LogicalType.INTERNAL_ID, ids);
      add(batch, chunk, doubles, ds);
      add(batch, chunk, floats, fs);
      // Every input is a window over rows [base, rows) of its buffers.
      for (int slot = 0; slot < 3; slot++) {
        batch.chunk(chunk).vector(slot).setBaseAndCount(base, rows - base);
      }
      batch.select(chunk, SelectionForm.ALL, null, rows - base);
      ExpressionEvaluator evaluator =
          batch.evaluator(
              pattern(
                  type,
                  ref(LogicalType.INTERNAL_ID, chunk, 0),
                  label("Q"),
                  ref(doubles, chunk, 1),
                  ref(floats, chunk, 2)));
      evaluator.evaluate();
      List<Object> expected = new ArrayList<>();
      int[] positions = new int[rows - base];
      for (int i = 0; i < positions.length; i++) {
        int r = base + i;
        positions[i] = i;
        expected.add(
            NestedTestValues.struct(
                new InternalId(1, r),
                "Q",
                r % 3 == 0 ? null : Double.doubleToRawLongBits(r + 0.5),
                r % 4 == 1 ? null : Float.floatToRawIntBits(r * 0.25f)));
      }
      assertEquals(expected, read(evaluator.resultVector(), positions));
    }
  }

  @Test
  void aNullInternalIdMakesTheValueNull() {
    try (Batch batch = nodes(5)) {
      batch.select(0, SelectionForm.ALL, null, 5);
      ExpressionEvaluator evaluator = batch.evaluator(nodeValue());
      evaluator.evaluate();
      assertTrue(!evaluator.resultVector().view().isValid(3), "row 3 has a null _ID");
      assertTrue(evaluator.resultVector().view().isValid(4));
    }
  }

  /** REL's {@code _ID} is field 3: a null there nulls the value even with valid endpoints. */
  @Test
  void aNullRelationshipInternalIdMakesTheValueNull() {
    try (Batch batch = rels(5)) {
      batch.select(1, SelectionForm.ALL, null, 5);
      ExpressionEvaluator evaluator = batch.evaluator(relValue());
      evaluator.evaluate();
      List<Object> expected = new ArrayList<>();
      for (int r = 0; r < 5; r++) {
        expected.add(expectedRel(r));
      }
      assertEquals(expected, read(evaluator.resultVector(), new int[] {0, 1, 2, 3, 4}));
      assertTrue(!evaluator.resultVector().view().isValid(3), "row 3 has a null _ID");
      assertTrue(evaluator.resultVector().view().isValid(2));
    }
  }

  @Test
  void aRelationshipValueBroadcastsItsFlatSource() {
    int rows = 7;
    for (SelectionForm form :
        List.of(SelectionForm.ALL, SelectionForm.INDEXED, SelectionForm.BITMASK)) {
      int[] positions =
          form == SelectionForm.ALL ? new int[] {0, 1, 2, 3, 4, 5, 6} : new int[] {0, 4, 6};
      try (Batch batch = new Batch()) {
        int bound = batch.addChunk(4);
        add(
            batch,
            bound,
            LogicalType.INTERNAL_ID,
            List.of(
                new InternalId(0, 10),
                new InternalId(0, 11),
                new InternalId(0, 12),
                new InternalId(0, 13)));
        batch.chunk(bound).setFlatSingleValue(2);
        int nbr = batch.addChunk(rows);
        List<Object> dst = new ArrayList<>();
        List<Object> ids = new ArrayList<>();
        List<Object> weights = new ArrayList<>();
        for (int r = 0; r < rows; r++) {
          dst.add(new InternalId(0, 100 + r));
          ids.add(new InternalId(2, 50 + r));
          weights.add(r % 3 == 0 ? null : (long) r);
        }
        add(batch, nbr, LogicalType.INTERNAL_ID, dst);
        add(batch, nbr, LogicalType.INTERNAL_ID, ids);
        add(batch, nbr, LogicalType.INT64, weights);
        batch.select(nbr, form, positions, rows);
        ExpressionEvaluator evaluator =
            batch.evaluator(
                pattern(
                    REL,
                    ref(LogicalType.INTERNAL_ID, bound, 0),
                    ref(LogicalType.INTERNAL_ID, nbr, 0),
                    label("KNOWS"),
                    ref(LogicalType.INTERNAL_ID, nbr, 1),
                    ref(LogicalType.INT64, nbr, 2)));
        evaluator.evaluate();
        assertEquals(batch.chunk(nbr).state(), evaluator.resultVector().state());
        List<Object> expected = new ArrayList<>();
        for (int r : positions) {
          expected.add(
              NestedTestValues.struct(
                  new InternalId(0, 12),
                  new InternalId(0, 100 + r),
                  "KNOWS",
                  new InternalId(2, 50 + r),
                  r % 3 == 0 ? null : (long) r));
        }
        assertEquals(expected, read(evaluator.resultVector(), positions), form.name());
      }
    }
  }

  @Test
  void labelReadsTheTableIndexedList() {
    try (Batch batch = new Batch()) {
      int chunk = batch.addChunk(3);
      add(
          batch,
          chunk,
          LogicalType.INTERNAL_ID,
          java.util.Arrays.asList(new InternalId(0, 4), new InternalId(2, 1), null));
      batch.select(chunk, SelectionForm.ALL, null, 3);
      ExpressionEvaluator evaluator = batch.evaluator(labelCall(chunk, "A", "", "C"));
      evaluator.evaluate();
      assertEquals(
          java.util.Arrays.asList("A", "C", null),
          read(evaluator.resultVector(), new int[] {0, 1, 2}));
    }
  }

  @Test
  void aTableIdOutsideTheLabelListFailsAndPublishesNothing() {
    try (Batch batch = new Batch()) {
      int chunk = batch.addChunk(2);
      add(
          batch,
          chunk,
          LogicalType.INTERNAL_ID,
          List.of(new InternalId(0, 0), new InternalId(5, 0)));
      batch.select(chunk, SelectionForm.ALL, null, 2);
      ExpressionEvaluator evaluator = batch.evaluator(labelCall(chunk, "A", "B"));
      ExpressionEvaluationException failure =
          assertThrows(ExpressionEvaluationException.class, evaluator::evaluate);
      assertEquals(
          "Runtime exception: LABEL table ID 5 is outside the label list.",
          failure.nativeMessage());
      assertEquals(1, failure.row());
      assertEquals(0, evaluator.resultVector().count(), "no partial publication");
    }
  }

  private static ExpressionDescription labelCall(int chunk, String... labels) {
    List<Utf8Constant> values = new ArrayList<>();
    for (String text : labels) {
      values.add(POOL.encode(text));
    }
    return new ExpressionDescription.Function(
        FunctionRegistry.LABEL,
        KernelDescriptors.lookup(
                ScalarImplementation.LABEL,
                List.of(PhysicalTypeId.INTERNAL_ID, PhysicalTypeId.LIST))
            .orElseThrow(),
        List.of(
            ref(LogicalType.INTERNAL_ID, chunk, 0),
            new ExpressionDescription.Literal(TAGS, values, source("labels"))),
        LogicalType.STRING,
        source("LABEL"));
  }

  /** The documented per-batch allowance: the operand and output view shells of one batch. */
  private static final long BATCH_SHELL_BYTES = 2048;

  /** Row counts of the measured batches, all inside the one warmed capacity {@code 1024}. */
  private static final int[] WARM_ROW_COUNTS = {1024, 1, 64, 333, 1023};

  @Tag("allocation")
  @Test
  void warmNodeValueBatchesAllocateOnlyTheirShells() {
    try (Batch batch = nodes(WARM_ROW_COUNTS[0])) {
      assertWarmBatches(
          "node", batch, 0, batch.evaluator(nodeValue()), PatternEvaluatorTest::expectedNode);
    }
  }

  @Tag("allocation")
  @Test
  void warmRelationshipValueBatchesAllocateOnlyTheirShells() {
    try (Batch batch = rels(WARM_ROW_COUNTS[0])) {
      assertWarmBatches(
          "rel", batch, 1, batch.evaluator(relValue()), PatternEvaluatorTest::expectedRel);
    }
  }

  /**
   * Warms {@code evaluator} at the chunk's full capacity, then measures batches of each smaller row
   * count of {@link #WARM_ROW_COUNTS} over the same vectors: no governed allocation, arena or scope
   * registration, heap bytes per batch within {@link #BATCH_SHELL_BYTES} and independent of the row
   * count, and the values of every count are still right.
   */
  private static void assertWarmBatches(
      String what,
      Batch batch,
      int chunk,
      ExpressionEvaluator evaluator,
      java.util.function.IntFunction<Object> expected) {
    Runnable run = evaluator::evaluate;
    batch.select(chunk, SelectionForm.ALL, null, WARM_ROW_COUNTS[0]);
    for (int i = 0; i < 500; i++) {
      run.run();
    }
    long owners = batch.ownersAllocated();
    long arenas = batch.arenasCreated();
    long registrations = batch.scopeRegistrations();
    long[] bytes = new long[WARM_ROW_COUNTS.length];
    for (int k = 0; k < WARM_ROW_COUNTS.length; k++) {
      int rows = WARM_ROW_COUNTS[k];
      batch.select(chunk, SelectionForm.ALL, null, rows);
      bytes[k] = AllocationBudget.bytesPerIteration(50, 100, run);
      int[] positions = {0, rows / 2, rows - 1};
      List<Object> values = new ArrayList<>();
      for (int position : positions) {
        values.add(expected.apply(position));
      }
      assertEquals(values, read(evaluator.resultVector(), positions), what + " " + rows + " rows");
      assertEquals(rows, evaluator.resultVector().count(), what + " " + rows + " rows");
      assertTrue(
          bytes[k] <= BATCH_SHELL_BYTES,
          what + " " + rows + " rows allocated " + bytes[k] + " bytes per batch");
    }
    assertEquals(owners, batch.ownersAllocated(), what + " governed allocation");
    assertEquals(arenas, batch.arenasCreated(), what + " arena creation");
    assertEquals(registrations, batch.scopeRegistrations(), what + " scope registration");
    for (int k = 1; k < bytes.length; k++) {
      AllocationBudget.assertRowCountIndependent(
          what + " " + WARM_ROW_COUNTS[k] + " vs " + WARM_ROW_COUNTS[0] + " rows",
          bytes[k],
          bytes[0],
          BATCH_SHELL_BYTES);
    }
  }
}
