package io.github.semyonsinchenko.ladybug4j.expression;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionForm;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.function.model.ScalarImplementation;
import io.github.semyonsinchenko.ladybug4j.function.testing.ExpressionCases;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.junit.jupiter.api.Test;

/**
 * The build-time interpreter kernels of the casts among {@code DATE} and the timestamp types, and
 * the timestamp comparisons through the {@code INT64} kernels, against the native expression
 * fixture: every {@code temporal-cast} value, every {@code temporal-cast-beyond-native} failure
 * with this project's message, every same-type {@code temporal-compare} and every {@code
 * temporal-mixed} comparison through native's common type. Valid rows of one operation run as one
 * indexed batch over all its rows, each failing row alone; literal and parameter operands, flat
 * operands and sliced vectors are covered separately.
 */
class TimestampKernelsTest {

  /** Native's common type of each mixed pair the fixture compares (design, native facts). */
  private static final Map<String, LogicalTypeId> COMMON =
      Map.of(
          "DATE TIMESTAMP", LogicalTypeId.TIMESTAMP,
          "DATE TIMESTAMP_NS", LogicalTypeId.TIMESTAMP_NS,
          "DATE TIMESTAMP_SEC", LogicalTypeId.TIMESTAMP_SEC,
          "DATE TIMESTAMP_TZ", LogicalTypeId.TIMESTAMP_TZ,
          "TIMESTAMP_MS TIMESTAMP_NS", LogicalTypeId.TIMESTAMP_NS,
          "TIMESTAMP_NS TIMESTAMP", LogicalTypeId.TIMESTAMP,
          "TIMESTAMP_SEC TIMESTAMP_MS", LogicalTypeId.TIMESTAMP_MS,
          "TIMESTAMP_TZ TIMESTAMP", LogicalTypeId.TIMESTAMP,
          "TIMESTAMP_TZ TIMESTAMP_NS", LogicalTypeId.TIMESTAMP_NS);

  /**
   * Spec scenario "Timestamp fixture equivalence": casts, with nulls and beyond-native failures.
   */
  @Test
  void castsEqualTheNativeValueOrFail() {
    Map<String, List<String[]>> valid = new TreeMap<>();
    for (String[] record : ExpressionCases.records("temporal-cast")) {
      valid.computeIfAbsent(record[0] + " " + record[1], k -> new ArrayList<>()).add(record);
    }
    int checked = 0;
    for (List<String[]> records : valid.values()) {
      LogicalType source = type(records.getFirst()[0]);
      LogicalType target = type(records.getFirst()[1]);
      try (Batch batch = new Batch()) {
        int chunk = batch.addChunk(records.size());
        int slot = vector(batch, chunk, source, records.stream().map(r -> r[2]).toList());
        batch.chunk(chunk).selectAll(records.size());
        ExpressionEvaluator evaluator =
            batch.evaluator(Descriptions.cast(Descriptions.ref(source, chunk, slot), target));
        evaluator.evaluate();
        for (int i = 0; i < records.size(); i++) {
          assertEquals(
              records.get(i)[3],
              rendered(evaluator.resultVector(), i, target),
              String.join(" ", records.get(i)));
          checked++;
        }
      }
    }
    for (String[] record : ExpressionCases.records("temporal-cast-beyond-native")) {
      LogicalType source = type(record[0]);
      try (Batch batch = new Batch()) {
        int chunk = batch.addChunk(1);
        int slot = vector(batch, chunk, source, List.of(record[2]));
        batch.chunk(chunk).selectAll(1);
        ExpressionEvaluator evaluator =
            batch.evaluator(
                Descriptions.cast(Descriptions.ref(source, chunk, slot), type(record[1])));
        ExpressionEvaluationException failure =
            assertThrows(
                ExpressionEvaluationException.class, evaluator::evaluate, String.join(" ", record));
        assertEquals(record[5], failure.nativeMessage(), String.join(" ", record));
        checked++;
      }
    }
    assertEquals(495, checked);
  }

  /** Same-type comparisons run the {@code INT64} kernels and equal native's truth. */
  @Test
  void sameTypeComparisonsEqualTheNativeTruth() {
    Map<String, List<String[]>> byOperation = new TreeMap<>();
    for (String[] record : ExpressionCases.records("temporal-compare")) {
      byOperation.computeIfAbsent(record[0] + " " + record[1], k -> new ArrayList<>()).add(record);
    }
    int checked = 0;
    for (List<String[]> records : byOperation.values()) {
      LogicalType type = type(records.getFirst()[0]);
      String operator = records.getFirst()[1];
      try (Batch batch = new Batch()) {
        int chunk = batch.addChunk(records.size());
        int left = vector(batch, chunk, type, records.stream().map(r -> r[2]).toList());
        int right = vector(batch, chunk, type, records.stream().map(r -> r[3]).toList());
        batch.chunk(chunk).selectAll(records.size());
        ExpressionDescription.Function comparison =
            (ExpressionDescription.Function)
                Descriptions.call(
                    operator,
                    LogicalType.BOOL,
                    Descriptions.ref(type, chunk, left),
                    Descriptions.ref(type, chunk, right));
        // Spec scenario "No timestamp-specific comparison body".
        assertEquals("ComparisonDefinitions", comparison.kernel().definition().owner());
        assertEquals(
            List.of(
                io.github.semyonsinchenko.ladybug4j.common.contract.Types.PhysicalTypeId.INT64,
                io.github.semyonsinchenko.ladybug4j.common.contract.Types.PhysicalTypeId.INT64),
            comparison.kernel().inputTypes());
        ExpressionEvaluator evaluator = batch.evaluator(comparison);
        evaluator.evaluate();
        for (int i = 0; i < records.size(); i++) {
          assertEquals(
              ExpressionCases.truth(records.get(i)[4]),
              FixtureVectors.truth(evaluator.resultVector(), i),
              String.join(" ", records.get(i)));
          checked++;
        }
      }
    }
    assertEquals(1080, checked);
  }

  /** Mixed comparisons cast both operands to native's common type, then compare. */
  @Test
  void mixedComparisonsEqualTheNativeTruth() {
    Map<String, List<String[]>> byOperation = new TreeMap<>();
    for (String[] record : ExpressionCases.records("temporal-mixed")) {
      byOperation
          .computeIfAbsent(record[0] + " " + record[1] + " " + record[2], k -> new ArrayList<>())
          .add(record);
    }
    int checked = 0;
    for (List<String[]> records : byOperation.values()) {
      String[] first = records.getFirst();
      LogicalType left = type(first[0]);
      LogicalType right = type(first[1]);
      LogicalType common = LogicalType.of(COMMON.get(first[0] + " " + first[1]));
      try (Batch batch = new Batch()) {
        int chunk = batch.addChunk(records.size());
        int l = vector(batch, chunk, left, records.stream().map(r -> r[3]).toList());
        int r = vector(batch, chunk, right, records.stream().map(rec -> rec[4]).toList());
        batch.chunk(chunk).selectAll(records.size());
        ExpressionEvaluator evaluator =
            batch.evaluator(
                Descriptions.call(
                    first[2],
                    LogicalType.BOOL,
                    Descriptions.cast(Descriptions.ref(left, chunk, l), common),
                    Descriptions.cast(Descriptions.ref(right, chunk, r), common)));
        evaluator.evaluate();
        for (int i = 0; i < records.size(); i++) {
          assertEquals(
              ExpressionCases.truth(records.get(i)[5]),
              FixtureVectors.truth(evaluator.resultVector(), i),
              String.join(" ", records.get(i)));
          checked++;
        }
      }
    }
    assertEquals(1350, checked);
  }

  /** Spec scenario "Values before the epoch" through the kernels. */
  @Test
  void valuesBeforeTheEpochTruncateOrFloor() {
    assertEquals("0", castOne("TIMESTAMP", "TIMESTAMP_MS", "-1"));
    assertEquals("-1", castOne("TIMESTAMP", "DATE", "-1"));
    assertEquals("0", castOne("TIMESTAMP_NS", "DATE", "-1"));
  }

  /**
   * Spec scenarios "Overflow" and "DATE beyond the timestamp range": the multiplication fails with
   * native's checked message, beyond native, which wraps.
   */
  @Test
  void overflowingConversionsFailBeyondNative() {
    assertEquals(
        "Overflow exception: Value 10000000000000 * 1000000 is not within INT64 range.",
        castFailure("TIMESTAMP_SEC", "TIMESTAMP", "10000000000000"));
    assertEquals(
        "Overflow exception: Value 200000000 * 86400000000 is not within INT64 range.",
        castFailure("DATE", "TIMESTAMP", "200000000"));
  }

  /**
   * A cast and a comparison over sliced vectors (a non-zero base) with an indexed selection of odd
   * rows: results land at the selected positions only, nulls stay null, and the unselected rows'
   * overflowing values never fail.
   */
  @Test
  void slicedVectorsWithAnIndexedSelection() {
    LogicalType ms = LogicalType.of(LogicalTypeId.TIMESTAMP_MS);
    LogicalType ts = LogicalType.of(LogicalTypeId.TIMESTAMP);
    int rows = 70;
    int base = 5;
    try (Batch batch = new Batch()) {
      int chunk = batch.addChunk(base + rows);
      ValueVector millis =
          sliced(
              batch,
              chunk,
              base,
              rows,
              row ->
                  row % 2 == 0 ? (Long) Long.MAX_VALUE : row % 7 == 1 ? null : (row - 35) * 1001L);
      ValueVector micros = sliced(batch, chunk, base, rows, row -> (row - 35) * 1_000_000L);
      int m = batch.add(chunk, millis);
      int t = batch.add(chunk, micros);
      int[] odd = new int[rows / 2];
      for (int i = 0; i < odd.length; i++) {
        odd[i] = 2 * i + 1;
      }
      batch.select(chunk, SelectionForm.INDEXED, odd, rows);
      ExpressionDescription cast = Descriptions.cast(Descriptions.ref(ms, chunk, m), ts);
      ExpressionEvaluator castEvaluator = batch.evaluator(cast);
      castEvaluator.evaluate();
      ExpressionEvaluator compare =
          batch.evaluator(
              Descriptions.call(
                  "LESS_THAN", LogicalType.BOOL, cast, Descriptions.ref(ts, chunk, t)));
      compare.evaluate();
      for (int position : odd) {
        if (position % 7 == 1) {
          assertTrue(castEvaluator.resultVector().isNull(position), "" + position);
          assertNull(FixtureVectors.truth(compare.resultVector(), position), "" + position);
          continue;
        }
        long expected = (position - 35) * 1001L * 1000L;
        assertEquals(expected, castEvaluator.resultVector().getLong(position), "" + position);
        assertEquals(
            expected < (position - 35) * 1_000_000L,
            FixtureVectors.truth(compare.resultVector(), position),
            "" + position);
      }
    }
  }

  /**
   * Spec scenario "Timestamp constants" for the scalar path: a {@code TIMESTAMP_NS} literal and a
   * {@code TIMESTAMP_TZ} parameter are flat 8-byte values, compared with every selected row; a
   * {@code DATE} literal casts to {@code TIMESTAMP} as a flat result.
   */
  @Test
  void literalAndParameterOperands() {
    LogicalType ns = LogicalType.of(LogicalTypeId.TIMESTAMP_NS);
    LogicalType tz = LogicalType.of(LogicalTypeId.TIMESTAMP_TZ);
    long parameter = 1_700_000_000_123_456L;
    try (Batch batch = new Batch()) {
      int chunk = batch.addChunk(4);
      int n = vector(batch, chunk, ns, List.of("-1", "0", ExpressionCases.NULL, "1"));
      int z =
          vector(
              batch,
              chunk,
              tz,
              List.of(
                  Long.toString(parameter - 1),
                  Long.toString(parameter),
                  Long.toString(parameter + 1),
                  ExpressionCases.NULL));
      batch.chunk(chunk).selectAll(4);
      ExpressionEvaluator literal =
          batch.evaluator(
              Descriptions.call(
                  "GREATER_THAN_EQUALS",
                  LogicalType.BOOL,
                  Descriptions.ref(ns, chunk, n),
                  new ExpressionDescription.Literal(ns, 0L, Descriptions.source("0"))));
      literal.evaluate();
      assertEquals(
          java.util.Arrays.asList(false, true, null, true), truths(literal.resultVector(), 4));
      ExpressionEvaluator withParameter =
          ExpressionEvaluators.create(
              Descriptions.call(
                  "LESS_THAN",
                  LogicalType.BOOL,
                  Descriptions.ref(tz, chunk, z),
                  new ExpressionDescription.Parameter(tz, 0, Descriptions.source("$tz"))),
              batch.chunks,
              ExecutionParameters.of(new Object[] {parameter}),
              batch.governor,
              batch.scope);
      try (withParameter) {
        withParameter.evaluate();
        assertEquals(
            java.util.Arrays.asList(true, false, false, null),
            truths(withParameter.resultVector(), 4));
      }
      ExpressionEvaluator flatCast =
          batch.evaluator(
              Descriptions.cast(
                  new ExpressionDescription.Literal(
                      LogicalType.of(LogicalTypeId.DATE), -1, Descriptions.source("-1")),
                  LogicalType.of(LogicalTypeId.TIMESTAMP)));
      flatCast.evaluate();
      assertTrue(flatCast.isResultFlat());
      ValueVector result = flatCast.resultVector();
      assertEquals(-86_400_000_000L, result.getLong(result.state().selection().lastPosition()));
    }
  }

  /**
   * Spec scenario "Interpreter coverage": every temporal cast descriptor has a build-time
   * interpreter kernel of its own, keyed by its definition, since the casts to one target share
   * their physical input type.
   */
  @Test
  void everyTemporalCastHasItsOwnInterpreterKernel() throws ReflectiveOperationException {
    java.util.Set<String> kernels = new java.util.HashSet<>();
    int descriptors = 0;
    for (var descriptor : io.github.semyonsinchenko.ladybug4j.function.KernelDescriptors.all()) {
      if (descriptor.implementation().isTemporalCast()) {
        assertFalse(descriptor.definition().isNone(), descriptor.toString());
        Kernel kernel = GeneratedKernels.lookup(descriptor);
        String method = descriptor.definition().method();
        String suffix = Character.toUpperCase(method.charAt(0)) + method.substring(1);
        // The family class runs this cast's own loops, named after its definition.
        assertTrue(
            java.util.Arrays.stream(kernel.getClass().getDeclaredMethods())
                .anyMatch(m -> m.getName().startsWith("run$") && m.getName().endsWith(suffix)),
            kernel.getClass().getSimpleName() + " has no loops of " + method);
        kernels.add(StructuralKernelAbiTest.loops(kernel));
        descriptors++;
      }
    }
    assertEquals(26, descriptors);
    assertEquals(26, kernels.size());
    assertTrue(ScalarImplementation.CAST_TO_TIMESTAMP_NS.isTemporalCast());
  }

  // ---------------------------------------------------------------------------------------------

  private static String castOne(String source, String target, String value) {
    try (Batch batch = new Batch()) {
      int chunk = batch.addChunk(1);
      int slot = vector(batch, chunk, type(source), List.of(value));
      batch.chunk(chunk).selectAll(1);
      ExpressionEvaluator evaluator =
          batch.evaluator(
              Descriptions.cast(Descriptions.ref(type(source), chunk, slot), type(target)));
      evaluator.evaluate();
      return rendered(evaluator.resultVector(), 0, type(target));
    }
  }

  private static String castFailure(String source, String target, String value) {
    try (Batch batch = new Batch()) {
      int chunk = batch.addChunk(1);
      int slot = vector(batch, chunk, type(source), List.of(value));
      batch.chunk(chunk).selectAll(1);
      ExpressionEvaluator evaluator =
          batch.evaluator(
              Descriptions.cast(Descriptions.ref(type(source), chunk, slot), type(target)));
      return assertThrows(ExpressionEvaluationException.class, evaluator::evaluate).nativeMessage();
    }
  }

  private static List<Boolean> truths(ValueVector vector, int rows) {
    List<Boolean> truths = new ArrayList<>();
    for (int row = 0; row < rows; row++) {
      truths.add(FixtureVectors.truth(vector, row));
    }
    return truths;
  }

  private static LogicalType type(String name) {
    return LogicalType.of(LogicalTypeId.valueOf(name));
  }

  /** A vector of raw fixture values: a {@code DATE} as its day count, a timestamp as its count. */
  private static int vector(Batch batch, int chunk, LogicalType type, List<String> texts) {
    ValueVector vector =
        ValueVector.allocate(
            VectorLayout.forPhysicalType(type.physicalType()),
            Math.max(texts.size(), 1),
            batch.chunk(chunk).state(),
            batch.governor,
            batch.scope);
    for (int row = 0; row < texts.size(); row++) {
      String text = texts.get(row);
      if (ExpressionCases.isNull(text)) {
        vector.setNull(row);
      } else if (type.id() == LogicalTypeId.DATE) {
        vector.setInt(row, Integer.parseInt(text));
      } else {
        vector.setLong(row, Long.parseLong(text));
      }
    }
    vector.setBaseAndCount(0, texts.size());
    return batch.add(chunk, vector);
  }

  /** A vector of {@code rows} values starting at {@code base}; {@code null} values are nulls. */
  private static ValueVector sliced(
      Batch batch, int chunk, int base, int rows, java.util.function.IntFunction<Long> values) {
    DataChunk data = batch.chunk(chunk);
    ValueVector vector =
        ValueVector.allocate(
            VectorLayout.fixedWidth(8, true),
            base + rows,
            data.state(),
            batch.governor,
            batch.scope);
    for (int row = 0; row < base; row++) {
      vector.setLong(row, Long.MIN_VALUE);
    }
    for (int row = 0; row < rows; row++) {
      Long value = values.apply(row);
      if (value == null) {
        vector.setNull(base + row);
      } else {
        vector.setLong(base + row, value);
      }
    }
    vector.setBaseAndCount(base, rows);
    return vector;
  }

  /** The raw value at {@code position} as the fixture prints it, or the fixture's null. */
  private static String rendered(ValueVector vector, int position, LogicalType type) {
    if (vector.isNull(position)) {
      return ExpressionCases.NULL;
    }
    return type.id() == LogicalTypeId.DATE
        ? Integer.toString(vector.getInt(position))
        : Long.toString(vector.getLong(position));
  }
}
