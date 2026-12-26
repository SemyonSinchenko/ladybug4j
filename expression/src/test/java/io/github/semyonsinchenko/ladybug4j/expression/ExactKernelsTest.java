package io.github.semyonsinchenko.ladybug4j.expression;

import static io.github.semyonsinchenko.ladybug4j.common.testing.NativeErrors.assertSameOutcome;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionForm;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.function.FunctionRegistry;
import io.github.semyonsinchenko.ladybug4j.function.model.FunctionOverload;
import io.github.semyonsinchenko.ladybug4j.function.testing.ExpressionCases;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

/**
 * The build-time interpreter kernels of {@code INT128}, {@code UINT128} and {@code DECIMAL} against
 * the native expression fixture: comparisons, arithmetic, negation and casts, with native's values
 * and errors, through the vector evaluators and the decimal kernel choice the physical mapper
 * makes. Valid rows of one operation run as one indexed batch; each failing row runs alone so its
 * own error is the one reported. The beyond-native records give this project's own outcome.
 */
class ExactKernelsTest {

  private static final FunctionRegistry REGISTRY = FunctionRegistry.builtIn();
  private static final Pattern DECIMAL = Pattern.compile("DECIMAL\\((\\d+), (\\d+)\\)");
  private static final BigInteger TWO_64 = BigInteger.ONE.shiftLeft(64);
  private static final Map<String, String> SYMBOLS =
      Map.of("ADD", "+", "SUBTRACT", "-", "MULTIPLY", "*", "DIVIDE", "/", "MODULO", "%");

  @Test
  void comparisonsEqualTheNativeTruth() {
    Map<String, List<String[]>> byOperation = new TreeMap<>();
    for (String[] record : ExpressionCases.records("exact-compare")) {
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
        ExpressionEvaluator evaluator =
            batch.evaluator(
                Descriptions.call(
                    operator,
                    LogicalType.BOOL,
                    Descriptions.ref(type, chunk, left),
                    Descriptions.ref(type, chunk, right)));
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
    assertTrue(checked > 3000, "checked " + checked);
  }

  @Test
  void arithmeticEqualsTheNativeValueOrError() {
    List<Case> cases = new ArrayList<>();
    for (String kind : List.of("exact-arith", "exact-arith-error")) {
      for (String[] record : ExpressionCases.records(kind)) {
        cases.add(
            new Case(
                record[0] + " " + record[1] + " " + record[2],
                List.of(record[3], record[4]),
                record[5],
                kind.endsWith("-error") ? Expect.NATIVE_ERROR : Expect.VALUE,
                String.join(" ", record)));
      }
    }
    for (String kind : List.of("exact-arith-beyond-native", "exact-arith-error-beyond-native")) {
      for (String[] record : ExpressionCases.records(kind)) {
        cases.add(
            new Case(
                record[0] + " " + record[1] + " " + record[2],
                List.of(record[3], record[4]),
                record[6],
                record[6].equals("fail") ? Expect.OVERFLOW : Expect.VALUE,
                String.join(" ", record)));
      }
    }
    int checked =
        run(
            cases,
            key -> {
              String[] parts = key.split(" (?=[A-Z])");
              return arithmetic(type(parts[0]), type(parts[1]), parts[2]);
            });
    assertTrue(checked > 2200, "checked " + checked);
  }

  @Test
  void negationEqualsTheNativeValueOrError() {
    List<Case> cases = new ArrayList<>();
    for (String kind : List.of("exact-negate", "exact-negate-error")) {
      for (String[] record : ExpressionCases.records(kind)) {
        cases.add(
            new Case(
                record[0],
                List.of(record[1]),
                record[2],
                kind.endsWith("-error") ? Expect.NATIVE_ERROR : Expect.VALUE,
                String.join(" ", record)));
      }
    }
    // Native wraps a non-zero UINT128; Ladybug4j fails as 0 - x.
    for (String[] record : ExpressionCases.records("exact-negate-beyond-native")) {
      cases.add(
          new Case(
              record[0],
              List.of(record[1]),
              record[3],
              Expect.OWN_ERROR,
              String.join(" ", record)));
    }
    int checked =
        run(
            cases,
            key -> {
              LogicalType type = type(key);
              return new Operation(
                  List.of(type),
                  type,
                  operands -> Descriptions.call("NEGATE", type, operands.getFirst()));
            });
    assertEquals(56, checked);
  }

  @Test
  void castsEqualTheNativeValueOrError() {
    List<Case> cases = new ArrayList<>();
    for (String kind : List.of("exact-cast", "exact-cast-error")) {
      for (String[] record : ExpressionCases.records(kind)) {
        cases.add(
            new Case(
                record[0] + " -> " + record[1],
                List.of(record[2]),
                record[3],
                kind.endsWith("-error") ? Expect.NATIVE_ERROR : Expect.VALUE,
                String.join(" ", record)));
      }
    }
    for (String kind : List.of("exact-cast-beyond-native", "exact-cast-error-beyond-native")) {
      for (String[] record : ExpressionCases.records(kind)) {
        cases.add(
            new Case(
                record[0] + " -> " + record[1],
                List.of(record[2]),
                record[4],
                record[4].equals("fail") ? Expect.OVERFLOW : Expect.VALUE,
                String.join(" ", record)));
      }
    }
    int checked =
        run(
            cases,
            key -> {
              String[] parts = key.split(" -> ");
              LogicalType source = type(parts[0]);
              LogicalType target = type(parts[1]);
              return new Operation(
                  List.of(source), target, operands -> castUnlessSame(operands.getFirst(), target));
            });
    assertTrue(checked > 4300, "checked " + checked);
  }

  @Test
  void a128BitResultIsWrittenAtEveryPositionOfASlicedSelection() {
    // UINT128 2^127 + i and INT128 -2^64 - i over every other row of 70: carries cross the words,
    // and the indexed selection writes 16-byte results at odd positions only.
    LogicalType int128 = LogicalType.of(LogicalTypeId.INT128);
    List<String> left = new ArrayList<>();
    List<String> right = new ArrayList<>();
    int[] odd = new int[35];
    for (int i = 0; i < 70; i++) {
      left.add(TWO_64.negate().subtract(BigInteger.valueOf(i)).toString());
      right.add(i % 7 == 0 ? ExpressionCases.NULL : TWO_64.subtract(BigInteger.ONE).toString());
      if (i % 2 == 1) {
        odd[i / 2] = i;
      }
    }
    try (Batch batch = new Batch()) {
      int chunk = batch.addChunk(70);
      int l = vector(batch, chunk, int128, left);
      int r = vector(batch, chunk, int128, right);
      batch.select(chunk, SelectionForm.INDEXED, odd, 70);
      ExpressionEvaluator evaluator =
          batch.evaluator(
              Descriptions.call(
                  "+",
                  int128,
                  Descriptions.ref(int128, chunk, l),
                  Descriptions.ref(int128, chunk, r)));
      evaluator.evaluate();
      for (int position : odd) {
        String expected =
            position % 7 == 0 ? ExpressionCases.NULL : BigInteger.valueOf(-1 - position).toString();
        assertEquals(expected, rendered(evaluator.resultVector(), position, int128), "" + position);
      }
    }
  }

  // ---------------------------------------------------------------------------------------------
  // Running fixture cases

  private enum Expect {
    VALUE,
    NATIVE_ERROR,
    /** A beyond-native failure with this project's own message, compared exactly. */
    OWN_ERROR,
    /** A beyond-native failure: an overflow with this project's own message. */
    OVERFLOW
  }

  /** One fixture record: the operation key, the operand texts and the expected outcome. */
  private record Case(
      String key, List<String> operands, String expected, Expect expect, String what) {}

  /** An operation over operand references, with its operand and result types. */
  private record Operation(
      List<LogicalType> operands,
      LogicalType result,
      Function<List<ExpressionDescription>, ExpressionDescription> build) {}

  /**
   * Runs the cases grouped by key: the non-failing rows of a key as one indexed batch over all its
   * rows, then each failing row alone. Returns the number of checked cases.
   */
  private static int run(List<Case> cases, Function<String, Operation> operations) {
    Map<String, List<Case>> byKey = new TreeMap<>();
    for (Case c : cases) {
      byKey.computeIfAbsent(c.key(), k -> new ArrayList<>()).add(c);
    }
    int checked = 0;
    for (var entry : byKey.entrySet()) {
      Operation operation = operations.apply(entry.getKey());
      List<Case> group = entry.getValue();
      List<Integer> valid = new ArrayList<>();
      for (int i = 0; i < group.size(); i++) {
        if (group.get(i).expect() == Expect.VALUE) {
          valid.add(i);
        }
      }
      try (Batch batch = new Batch()) {
        int chunk = batch.addChunk(group.size());
        List<ExpressionDescription> operands = new ArrayList<>();
        for (int o = 0; o < operation.operands().size(); o++) {
          int index = o;
          LogicalType type = operation.operands().get(o);
          int slot =
              vector(batch, chunk, type, group.stream().map(c -> c.operands().get(index)).toList());
          operands.add(Descriptions.ref(type, chunk, slot));
        }
        batch.select(
            chunk,
            SelectionForm.INDEXED,
            valid.stream().mapToInt(Integer::intValue).toArray(),
            group.size());
        ExpressionEvaluator evaluator = batch.evaluator(operation.build().apply(operands));
        evaluator.evaluate();
        for (int position : valid) {
          Case c = group.get(position);
          assertEquals(
              c.expected(),
              rendered(evaluator.resultVector(), position, operation.result()),
              c.what());
          checked++;
        }
      }
      for (Case c : group) {
        if (c.expect() == Expect.VALUE) {
          continue;
        }
        String message = failure(operation, c.operands());
        if (c.expect() == Expect.NATIVE_ERROR) {
          assertSameOutcome(c.expected(), message, c.what());
        } else if (c.expect() == Expect.OWN_ERROR) {
          assertEquals(c.expected(), message, c.what());
        } else {
          assertTrue(message.startsWith("Overflow exception: "), c.what() + ": " + message);
        }
        checked++;
      }
    }
    return checked;
  }

  /** Runs a one-row operation and returns native's message of its failure. */
  private static String failure(Operation operation, List<String> values) {
    try (Batch batch = new Batch()) {
      int chunk = batch.addChunk(1);
      List<ExpressionDescription> operands = new ArrayList<>();
      for (int o = 0; o < values.size(); o++) {
        LogicalType type = operation.operands().get(o);
        operands.add(
            Descriptions.ref(type, chunk, vector(batch, chunk, type, List.of(values.get(o)))));
      }
      batch.chunk(chunk).selectAll(1);
      ExpressionEvaluator evaluator = batch.evaluator(operation.build().apply(operands));
      ExpressionEvaluationException failure =
          assertThrows(ExpressionEvaluationException.class, evaluator::evaluate);
      assertNotNull(failure.nativeMessage());
      return failure.nativeMessage();
    }
  }

  // ---------------------------------------------------------------------------------------------
  // Descriptions, as the binder and the physical mapper build them

  /**
   * Native's arithmetic over two 128-bit or two decimal operands: decimal {@code +}, {@code -} and
   * {@code %} cast both operands to the result type, while {@code *} keeps them.
   */
  private static Operation arithmetic(LogicalType left, LogicalType right, String operator) {
    String symbol = SYMBOLS.get(operator);
    if (left.id() != LogicalTypeId.DECIMAL) {
      return new Operation(
          List.of(left, right),
          left,
          operands -> Descriptions.call(symbol, left, operands.get(0), operands.get(1)));
    }
    LogicalType result = decimalResult(operator, decimal(left), decimal(right));
    if (operator.equals("MULTIPLY")) {
      return new Operation(
          List.of(left, right),
          result,
          operands -> Descriptions.call(symbol, result, operands.get(0), operands.get(1)));
    }
    return new Operation(
        List.of(left, right),
        result,
        operands ->
            Descriptions.call(
                symbol,
                result,
                castUnlessSame(operands.get(0), result),
                castUnlessSame(operands.get(1), result)));
  }

  /** A cast, which the binder drops when the operand already has the target type. */
  private static ExpressionDescription castUnlessSame(
      ExpressionDescription operand, LogicalType target) {
    return operand.logicalType().equals(target) ? operand : cast(operand, target);
  }

  /** The CAST overload of the operand's type to {@code target}'s ID, as the binder chooses it. */
  private static ExpressionDescription cast(ExpressionDescription operand, LogicalType target) {
    FunctionOverload overload =
        REGISTRY.lookup("CAST").orElseThrow().overloads().stream()
            .filter(
                o ->
                    o.parameterTypes().equals(List.of(operand.logicalType().id()))
                        && o.returnType() == target.id())
            .findFirst()
            .orElseThrow(() -> new AssertionError("no CAST " + operand.logicalType() + target));
    return Descriptions.function(overload, target, operand);
  }

  /** Native resultingParams of {@code +}, {@code -}, {@code *} and {@code %}. */
  private static LogicalType decimalResult(String operator, int[] left, int[] right) {
    int p1 = left[0];
    int s1 = left[1];
    int p2 = right[0];
    int s2 = right[1];
    return switch (operator) {
      case "ADD", "SUBTRACT" -> {
        int precision = Math.min(38, Math.max(s1, s2) + Math.max(p1 - s1, p2 - s2) + 1);
        int scale = Math.min(precision, Math.max(s1, s2));
        if (Math.max(p1 - s1, p2 - s2) < Math.min(38, precision) - scale) {
          scale = Math.min(precision, 38) - Math.max(p1 - s1, p2 - s2);
        }
        yield LogicalType.decimal(precision, scale);
      }
      case "MULTIPLY" -> LogicalType.decimal(p1 + p2 + 1, s1 + s2);
      default -> {
        int precision = Math.min(38, Math.min(p1 - s1, p2 - s2) + Math.max(s1, s2));
        yield LogicalType.decimal(precision, Math.min(precision, Math.max(s1, s2)));
      }
    };
  }

  // ---------------------------------------------------------------------------------------------
  // Types and values

  private static LogicalType type(String text) {
    Matcher matcher = DECIMAL.matcher(text);
    return matcher.matches()
        ? LogicalType.decimal(
            Integer.parseInt(matcher.group(1)), Integer.parseInt(matcher.group(2)))
        : LogicalType.of(LogicalTypeId.valueOf(text));
  }

  private static int[] decimal(LogicalType type) {
    LogicalType.DecimalTypeInfo info = (LogicalType.DecimalTypeInfo) type.extraTypeInfo();
    return new int[] {info.precision(), info.scale()};
  }

  /**
   * A vector of fixture values: integers and decimals as their exact (scaled) integer in their
   * physical width, floating values as their hex bit pattern.
   */
  private static int vector(Batch batch, int chunk, LogicalType type, List<String> texts) {
    ValueVector vector =
        ValueVector.allocate(
            VectorLayout.forPhysicalType(type.physicalType()),
            Math.max(texts.size(), 1),
            batch.chunk(chunk).state(),
            batch.governor,
            batch.scope);
    int width = type.physicalType().width();
    for (int row = 0; row < texts.size(); row++) {
      String text = texts.get(row);
      if (ExpressionCases.isNull(text)) {
        vector.setNull(row);
        continue;
      }
      BigInteger value = exact(type, text);
      switch (width) {
        case 16 -> vector.setInt128(row, value.longValue(), value.shiftRight(64).longValue());
        case 8 -> vector.setLong(row, value.longValue());
        case 4 -> vector.setInt(row, value.intValue());
        case 2 -> vector.setShort(row, value.shortValue());
        default -> vector.setByte(row, value.byteValue());
      }
    }
    vector.setBaseAndCount(0, texts.size());
    return batch.add(chunk, vector);
  }

  private static BigInteger exact(LogicalType type, String text) {
    return switch (type.id()) {
      case DECIMAL -> new BigDecimal(text).setScale(decimal(type)[1]).unscaledValue();
      case DOUBLE, FLOAT -> new BigInteger(text, 16);
      default -> new BigInteger(text);
    };
  }

  /** The value at {@code position} as the fixture prints it, or the fixture's null. */
  private static String rendered(ValueVector vector, int position, LogicalType type) {
    if (vector.isNull(position)) {
      return ExpressionCases.NULL;
    }
    return switch (type.id()) {
      case DOUBLE -> HexFormat.of().toHexDigits(vector.getLong(position));
      case FLOAT -> HexFormat.of().toHexDigits(vector.getInt(position));
      case DECIMAL ->
          new BigDecimal(integer(vector, position, type), decimal(type)[1]).toPlainString();
      default -> integer(vector, position, type).toString();
    };
  }

  private static BigInteger integer(ValueVector vector, int position, LogicalType type) {
    boolean unsigned = type.id().name().startsWith("UINT");
    BigInteger value =
        switch (type.physicalType().width()) {
          case 16 ->
              BigInteger.valueOf(vector.int128High(position))
                  .shiftLeft(64)
                  .add(new BigInteger(Long.toUnsignedString(vector.int128Low(position))));
          case 8 -> BigInteger.valueOf(vector.getLong(position));
          case 4 -> BigInteger.valueOf(vector.getInt(position));
          case 2 -> BigInteger.valueOf(vector.getShort(position));
          default -> BigInteger.valueOf(vector.getByte(position));
        };
    int bits = type.physicalType().width() * 8;
    return unsigned && value.signum() < 0 ? value.add(BigInteger.ONE.shiftLeft(bits)) : value;
  }
}
