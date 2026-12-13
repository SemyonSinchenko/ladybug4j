package io.github.semyonsinchenko.ladybug4j.expression;

import static io.github.semyonsinchenko.ladybug4j.common.testing.NativeErrors.assertSameOutcome;
import static io.github.semyonsinchenko.ladybug4j.expression.Descriptions.call;
import static io.github.semyonsinchenko.ladybug4j.expression.Descriptions.ref;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.testing.TestVectors;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionForm;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.function.testing.ExpressionCases;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * The build-time interpreter kernels of every integer width against the native expression fixture:
 * comparisons, checked arithmetic, negation and casts, with native's values and errors. Valid rows
 * run as one indexed batch; each failing row runs alone so its own error is the one reported.
 */
class IntegerKernelsTest {

  private static final Map<String, String> SYMBOLS =
      Map.of("ADD", "+", "SUBTRACT", "-", "MULTIPLY", "*", "DIVIDE", "/", "MODULO", "%");

  private static Long field(String text) {
    return ExpressionCases.isNull(text) ? null : new BigInteger(text).longValue();
  }

  /** The value at {@code position} as native prints it, or null. */
  private static String rendered(ValueVector vector, int position, LogicalTypeId type) {
    if (vector.isNull(position)) {
      return ExpressionCases.NULL;
    }
    boolean unsigned = type.name().startsWith("UINT");
    return switch (type.physicalType().width()) {
      case 8 ->
          unsigned
              ? Long.toUnsignedString(vector.getLong(position))
              : Long.toString(vector.getLong(position));
      case 4 ->
          unsigned
              ? Integer.toUnsignedString(vector.getInt(position))
              : Integer.toString(vector.getInt(position));
      case 2 ->
          Integer.toString(
              unsigned
                  ? Short.toUnsignedInt(vector.getShort(position))
                  : vector.getShort(position));
      default ->
          Integer.toString(
              unsigned ? Byte.toUnsignedInt(vector.getByte(position)) : vector.getByte(position));
    };
  }

  private static int vector(Batch batch, int chunk, LogicalTypeId type, List<String> fields) {
    return batch.add(
        chunk,
        TestVectors.integers(
            batch.chunk(chunk).state(),
            batch.governor,
            batch.scope,
            type.physicalType().width(),
            fields.stream().map(IntegerKernelsTest::field).toArray(Long[]::new)));
  }

  /** Runs a one-row expression and returns native's message of its failure. */
  private static String failure(String name, LogicalTypeId type, String... fields) {
    try (Batch batch = new Batch()) {
      int chunk = batch.addChunk(1);
      List<ExpressionDescription> children = new ArrayList<>();
      for (String value : fields) {
        children.add(ref(type, chunk, vector(batch, chunk, type, List.of(value))));
      }
      batch.chunk(chunk).selectAll(1);
      ExpressionEvaluator evaluator =
          batch.evaluator(call(name, children.toArray(ExpressionDescription[]::new)));
      return assertThrows(ExpressionEvaluationException.class, evaluator::evaluate).nativeMessage();
    }
  }

  @Test
  void arithmeticEqualsTheNativeValueOrError() {
    int checked = 0;
    for (String operator : SYMBOLS.keySet()) {
      Map<String, List<String[]>> byType = new java.util.TreeMap<>();
      for (String kind : List.of("int-arith", "int-arith-error")) {
        for (String[] record : ExpressionCases.records(kind)) {
          if (record[1].equals(operator)) {
            byType
                .computeIfAbsent(record[0], t -> new ArrayList<>())
                .add(new String[] {kind, record[2], record[3], record[4]});
          }
        }
      }
      for (var entry : byType.entrySet()) {
        LogicalTypeId type = LogicalTypeId.valueOf(entry.getKey());
        List<String[]> pairs = entry.getValue();
        List<Integer> valid = new ArrayList<>();
        for (int i = 0; i < pairs.size(); i++) {
          if (pairs.get(i)[0].equals("int-arith")) {
            valid.add(i);
          }
        }
        try (Batch batch = new Batch()) {
          int chunk = batch.addChunk(pairs.size());
          int left = vector(batch, chunk, type, pairs.stream().map(p -> p[1]).toList());
          int right = vector(batch, chunk, type, pairs.stream().map(p -> p[2]).toList());
          batch.select(
              chunk,
              SelectionForm.INDEXED,
              valid.stream().mapToInt(Integer::intValue).toArray(),
              pairs.size());
          ExpressionEvaluator evaluator =
              batch.evaluator(
                  call(SYMBOLS.get(operator), ref(type, chunk, left), ref(type, chunk, right)));
          evaluator.evaluate();
          for (int position : valid) {
            String[] pair = pairs.get(position);
            assertEquals(
                pair[3],
                rendered(evaluator.resultVector(), position, type),
                type + " " + pair[1] + " " + operator + " " + pair[2]);
            checked++;
          }
        }
        for (String[] pair : pairs) {
          if (pair[0].equals("int-arith-error")) {
            assertSameOutcome(pair[3], failure(SYMBOLS.get(operator), type, pair[1], pair[2]));
            checked++;
          }
        }
      }
    }
    assertTrue(checked > 1300, "checked " + checked);
  }

  @Test
  void negationEqualsTheNativeValueOrError() {
    for (String[] record : ExpressionCases.records("int-negate")) {
      LogicalTypeId type = LogicalTypeId.valueOf(record[0]);
      try (Batch batch = new Batch()) {
        int chunk = batch.addChunk(1);
        int slot = vector(batch, chunk, type, List.of(record[1]));
        batch.chunk(chunk).selectAll(1);
        ExpressionEvaluator negate = batch.evaluator(call("NEGATE", ref(type, chunk, slot)));
        negate.evaluate();
        assertEquals(record[2], rendered(negate.resultVector(), 0, type), String.join(" ", record));
      }
    }
    for (String[] record : ExpressionCases.records("int-negate-error")) {
      assertSameOutcome(record[2], failure("NEGATE", LogicalTypeId.valueOf(record[0]), record[1]));
    }
    // Native wraps a non-zero unsigned value; Ladybug4j fails as 0 - x.
    List<String[]> beyond = ExpressionCases.records("int-negate-beyond-native");
    assertTrue(beyond.size() >= 12);
    for (String[] record : beyond) {
      assertEquals(record[3], failure("NEGATE", LogicalTypeId.valueOf(record[0]), record[1]));
    }
  }

  @Test
  void comparisonsEqualTheNativeTruth() {
    Map<String, List<String[]>> byType = new java.util.TreeMap<>();
    for (String[] record : ExpressionCases.records("int-compare")) {
      byType.computeIfAbsent(record[0] + " " + record[1], t -> new ArrayList<>()).add(record);
    }
    for (var entry : byType.entrySet()) {
      List<String[]> records = entry.getValue();
      LogicalTypeId type = LogicalTypeId.valueOf(records.get(0)[0]);
      String operator = records.get(0)[1];
      try (Batch batch = new Batch()) {
        int chunk = batch.addChunk(records.size());
        int left = vector(batch, chunk, type, records.stream().map(r -> r[2]).toList());
        int right = vector(batch, chunk, type, records.stream().map(r -> r[3]).toList());
        batch.chunk(chunk).selectAll(records.size());
        ExpressionEvaluator evaluator =
            batch.evaluator(call(operator, ref(type, chunk, left), ref(type, chunk, right)));
        evaluator.evaluate();
        for (int i = 0; i < records.size(); i++) {
          assertEquals(
              ExpressionCases.truth(records.get(i)[4]),
              FixtureVectors.truth(evaluator.resultVector(), i),
              String.join(" ", records.get(i)));
        }
      }
    }
  }

  @Test
  void castsEqualTheNativeValueOrError() {
    Map<String, List<String[]>> byPair = new java.util.TreeMap<>();
    for (String[] record : ExpressionCases.records("int-cast")) {
      byPair.computeIfAbsent(record[0] + " " + record[1], t -> new ArrayList<>()).add(record);
    }
    for (var entry : byPair.entrySet()) {
      List<String[]> records = entry.getValue();
      LogicalTypeId source = LogicalTypeId.valueOf(records.get(0)[0]);
      LogicalTypeId target = LogicalTypeId.valueOf(records.get(0)[1]);
      try (Batch batch = new Batch()) {
        int chunk = batch.addChunk(records.size());
        int slot = vector(batch, chunk, source, records.stream().map(r -> r[2]).toList());
        batch.chunk(chunk).selectAll(records.size());
        ExpressionEvaluator cast =
            batch.evaluator(call("TO_" + target.name(), ref(source, chunk, slot)));
        cast.evaluate();
        for (int i = 0; i < records.size(); i++) {
          assertEquals(
              records.get(i)[3],
              rendered(cast.resultVector(), i, target),
              String.join(" ", records.get(i)));
        }
      }
    }
    for (String[] record : ExpressionCases.records("int-cast-error")) {
      assertSameOutcome(
          record[3],
          failure("TO_" + record[1], LogicalTypeId.valueOf(record[0]), record[2]),
          String.join(" ", record));
    }
  }
}
