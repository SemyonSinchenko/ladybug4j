package io.github.semyonsinchenko.ladybug4j.expression;

import static org.junit.jupiter.api.Assertions.assertEquals;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.Int128;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.PhysicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.testing.NestedTestValues;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.common.types.internal.IntervalMath;
import io.github.semyonsinchenko.ladybug4j.function.FunctionRegistry;
import io.github.semyonsinchenko.ladybug4j.function.KernelDescriptor;
import io.github.semyonsinchenko.ladybug4j.function.KernelDescriptors;
import io.github.semyonsinchenko.ladybug4j.function.model.FunctionOverload;
import io.github.semyonsinchenko.ladybug4j.function.model.ScalarImplementation;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * The {@code INTERVAL} element and key kernels of {@code IN}, {@code LIST_CONTAINS}, {@code
 * LIST_POSITION} and {@code MAP_EXTRACT}: an element or key matches by the normalized rule, a
 * recorded divergence from native, which compares the three fields. The overloads are not query
 * reachable before the {@code INTERVAL} contract flip, so these run the kernels directly.
 */
class IntervalElementKernelsTest {

  private static final FunctionRegistry REGISTRY = FunctionRegistry.builtIn();
  private static final LogicalType INTERVAL = LogicalType.of(LogicalTypeId.INTERVAL);
  private static final LogicalType INTERVALS = LogicalType.list(INTERVAL);
  private static final long HOUR = 3_600_000_000L;
  private static final Int128 ONE_MONTH = interval(1, 0, 0);
  private static final Int128 THIRTY_DAYS = interval(0, 30, 0);
  private static final Int128 ONE_DAY = interval(0, 1, 0);
  private static final Int128 TWENTY_FOUR_HOURS = interval(0, 0, 24 * HOUR);

  private static Int128 interval(int months, int days, long micros) {
    return new Int128(IntervalMath.word0(months, days), micros);
  }

  @Test
  void membershipUsesTheNormalizedRule() {
    List<Object> lists =
        Arrays.asList(
            List.of(ONE_DAY),
            List.of(ONE_MONTH),
            List.of(ONE_DAY),
            Arrays.asList(null, interval(0, 2, 0), TWENTY_FOUR_HOURS),
            List.of(interval(0, 2, 0)),
            null,
            List.of());
    List<Object> values =
        Arrays.asList(
            TWENTY_FOUR_HOURS, THIRTY_DAYS, TWENTY_FOUR_HOURS, ONE_DAY, ONE_DAY, ONE_DAY, ONE_DAY);
    assertEquals(
        Arrays.asList(true, true, true, true, false, null, false),
        evaluate(ScalarImplementation.LIST_CONTAINS, "LIST_CONTAINS", INTERVALS, lists, values));
    assertEquals(
        Arrays.asList(1L, 1L, 1L, 3L, 0L, null, 0L),
        evaluate(ScalarImplementation.LIST_POSITION, "LIST_POSITION", INTERVALS, lists, values));
  }

  @Test
  void aNullElementOperandIsNull() {
    assertEquals(
        Arrays.asList((Object) null),
        evaluate(
            ScalarImplementation.LIST_CONTAINS,
            "LIST_CONTAINS",
            INTERVALS,
            Arrays.asList(List.of(ONE_DAY)),
            Arrays.asList((Object) null)));
  }

  @Test
  void mapExtractMatchesKeysByTheNormalizedRule() {
    LogicalType map = LogicalType.map(INTERVAL, LogicalType.INT64);
    List<Object> maps =
        Arrays.asList(
            List.of(entry(ONE_DAY, 1L)),
            List.of(entry(ONE_MONTH, 1L), entry(interval(0, 2, 0), 2L), entry(THIRTY_DAYS, 3L)),
            List.of(entry(null, 7L), entry(ONE_DAY, 8L)),
            List.of(entry(ONE_DAY, 9L)));
    List<Object> keys =
        Arrays.asList(TWENTY_FOUR_HOURS, interval(0, 0, 720 * HOUR), ONE_DAY, ONE_MONTH);
    assertEquals(
        Arrays.asList(List.of(1L), List.of(1L, 3L), List.of(8L), List.of()),
        evaluate(ScalarImplementation.MAP_EXTRACT, "MAP_EXTRACT", map, maps, keys));
  }

  private static NestedTestValues.Struct entry(Int128 key, long value) {
    return NestedTestValues.struct(key, value);
  }

  private static List<Object> evaluate(
      ScalarImplementation implementation,
      String name,
      LogicalType containerType,
      List<Object> containers,
      List<Object> values) {
    try (Batch batch = new Batch()) {
      int rows = containers.size();
      int chunk = batch.addChunk(rows);
      int container =
          batch.add(
              chunk,
              NestedTestValues.vector(
                  containerType,
                  containers,
                  batch.chunk(chunk).state(),
                  batch.governor,
                  batch.scope));
      int value =
          batch.add(
              chunk,
              NestedTestValues.vector(
                  INTERVAL, values, batch.chunk(chunk).state(), batch.governor, batch.scope));
      batch.chunk(chunk).selectAll(rows);
      KernelDescriptor kernel =
          KernelDescriptors.lookup(
                  implementation, List.of(PhysicalTypeId.LIST, PhysicalTypeId.INTERVAL))
              .orElseThrow();
      FunctionOverload overload =
          REGISTRY
              .lookup(name)
              .orElseThrow()
              .matchScalar(List.of(containerType.id(), LogicalTypeId.INTERVAL));
      LogicalType result =
          switch (implementation) {
            case LIST_CONTAINS -> LogicalType.BOOL;
            case LIST_POSITION -> LogicalType.INT64;
            default -> LogicalType.list(LogicalType.INT64);
          };
      ExpressionEvaluator evaluator =
          batch.evaluator(
              new ExpressionDescription.Function(
                  overload,
                  kernel,
                  List.of(
                      Descriptions.ref(containerType, chunk, container),
                      Descriptions.ref(INTERVAL, chunk, value)),
                  result,
                  Descriptions.source(name)));
      evaluator.evaluate();
      List<Object> out = new ArrayList<>();
      for (int row = 0; row < rows; row++) {
        out.add(NestedTestValues.read(evaluator.resultVector().view(), row));
      }
      return out;
    }
  }
}
