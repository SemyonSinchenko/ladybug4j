package io.github.semyonsinchenko.ladybug4j.function;

import static io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId.*;
import static io.github.semyonsinchenko.ladybug4j.common.testing.NativeErrors.assertSameOutcome;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.function.model.FunctionDescriptor;
import java.util.List;
import org.junit.jupiter.api.Test;

/** Overload matching, cast rules, and the native mismatch message. */
class FunctionMatcherTest {

  private static final String BINDER_PREFIX = "Binder exception: ";

  private final FunctionRegistry registry = FunctionRegistry.builtIn();

  @Test
  void mismatchMessagesEqualTheOracle() {
    assertMismatch("contains-mismatch-node", "CONTAINS", List.of(NODE, STRING), null);
    assertMismatch("date-mismatch-arity", "DATE", List.of(STRING, STRING), null);
    assertMismatch("date-mismatch-node", "DATE", List.of(NODE), null);
    // v0.22.1 rewrites a primary-key COUNT argument to the internal ID before matching.
    assertMismatch("count-mismatch-arity", "COUNT", List.of(INTERNAL_ID, INTERNAL_ID), false);
  }

  private void assertMismatch(
      String id, String function, List<LogicalTypeId> inputs, Boolean aggregateDistinct) {
    FunctionDescriptor descriptor = registry.lookup(function).orElseThrow();
    FunctionMismatchException failure =
        assertThrows(
            FunctionMismatchException.class,
            () -> {
              if (aggregateDistinct == null) {
                descriptor.matchScalar(inputs);
              } else {
                descriptor.matchAggregate(inputs, aggregateDistinct);
              }
            });
    assertSameOutcome(
        withDecimalCount(BinderOracleRecords.entry(id).message()),
        BINDER_PREFIX + failure.getMessage(),
        id);
  }

  /**
   * Native's message with Ladybug4j's two COUNT-over-decimal overloads, which the "Expected:" list
   * of a COUNT mismatch names after native's overloads.
   */
  static String withDecimalCount(String nativeMessage) {
    if (!nativeMessage.startsWith(BINDER_PREFIX + "Function COUNT did not receive")) {
      return nativeMessage;
    }
    String overloads = "          DISTINCT (DECIMAL) -> INT64\n          (DECIMAL) -> INT64\n";
    return nativeMessage.substring(0, nativeMessage.length() - 1) + overloads + "\n";
  }

  @Test
  void scalarMatchingUsesCastCostThenBestMatch() {
    FunctionDescriptor contains = registry.lookup("CONTAINS").orElseThrow();
    // INT64 -> STRING has a defined (high) cost, so native accepts and casts.
    assertEquals(
        List.of(STRING, STRING), contains.matchScalar(List.of(INT64, STRING)).parameterTypes());
    assertEquals(
        List.of(STRING, STRING), contains.matchScalar(List.of(ANY, STRING)).parameterTypes());
    FunctionDescriptor equals = registry.lookup("EQUALS").orElseThrow();
    // Equal-cost candidates: ANY inputs cost 1 against every overload; getBestMatch prefers STRING.
    assertEquals(List.of(STRING, STRING), equals.matchScalar(List.of(ANY, ANY)).parameterTypes());
    // INT64 -> SERIAL costs 0, so (INT64,INT64) ties with (SERIAL,SERIAL); the earlier wins.
    assertEquals(List.of(INT64, INT64), equals.matchScalar(List.of(INT64, INT64)).parameterTypes());
    // A direct call with INT32 is cheaper as SERIAL (100 + 0) than as INT64 (101 + 0), as native.
    assertEquals(
        List.of(SERIAL, SERIAL), equals.matchScalar(List.of(INT32, INT64)).parameterTypes());
  }

  @Test
  void aggregateMatchingIsExactWithTheDistinctFlag() {
    FunctionDescriptor count = registry.lookup("COUNT").orElseThrow();
    assertEquals(true, count.matchAggregate(List.of(STRING), true).distinct());
    assertEquals(false, count.matchAggregate(List.of(STRING), false).distinct());
    assertEquals(List.of(DATE), count.matchAggregate(List.of(DATE), false).parameterTypes());
    // An unresolved ANY input defers to the first overload of matching DISTINCT-ness.
    assertEquals(List.of(INTERNAL_ID), count.matchAggregate(List.of(ANY), false).parameterTypes());
    FunctionDescriptor star = registry.lookup("COUNT_STAR").orElseThrow();
    FunctionMismatchException failure =
        assertThrows(
            FunctionMismatchException.class, () -> star.matchAggregate(List.of(INT64), false));
    assertEquals(
        "Function COUNT_STAR did not receive correct arguments:\n"
            + "Actual:   (INT64)\n"
            + "Expected: () -> INT64\n\n",
        failure.getMessage());
  }

  @Test
  void castCostsFollowTheNativeTable() {
    assertEquals(0, CastRules.castCost(INT64, INT64));
    assertEquals(1, CastRules.castCost(ANY, DATE));
    assertEquals(149, CastRules.castCost(INT64, STRING));
    assertEquals(149, CastRules.castCost(DATE, STRING));
    assertEquals(CastRules.UNDEFINED, CastRules.castCost(INTERNAL_ID, STRING));
    assertEquals(CastRules.UNDEFINED, CastRules.castCost(STRING, INT64));
    assertEquals(101, CastRules.castCost(INT32, INT64));
    assertEquals(120, CastRules.castCost(DATE, TIMESTAMP));
    assertEquals(CastRules.UNDEFINED, CastRules.castCost(TIMESTAMP, DATE));
    assertEquals(CastRules.UNDEFINED, CastRules.castCost(BOOL, INT64));
    assertEquals(0, CastRules.castCost(SERIAL, INT64));
  }

  @Test
  void typeCombinationFollowsNative() {
    assertEquals(DATE, CastRules.tryGetMaxLogicalType(DATE, STRING));
    assertEquals(INT64, CastRules.tryGetMaxLogicalType(STRING, INT64));
    assertEquals(STRING, CastRules.tryGetMaxLogicalType(ANY, STRING));
    assertEquals(STRING, CastRules.tryGetMaxLogicalType(STRING, ANY));
    assertEquals(INT64, CastRules.tryGetMaxLogicalType(ANY, INT64));
    assertEquals(INT64, CastRules.tryGetMaxLogicalType(INT32, INT64));
    assertEquals(TIMESTAMP, CastRules.tryGetMaxLogicalType(DATE, TIMESTAMP));
    assertEquals(INT128, CastRules.tryGetMaxLogicalType(UINT64, INT64));
    assertEquals(DOUBLE, CastRules.tryGetMaxLogicalType(UINT128, INT64));
    assertNull(CastRules.tryGetMaxLogicalType(DATE, INT64));
    assertNull(CastRules.tryGetMaxLogicalType(BOOL, INT64));
    assertNull(CastRules.tryGetMaxLogicalType(DATE, BOOL));
    assertEquals(true, CastRules.hasImplicitCast(INT64, STRING));
    assertEquals(false, CastRules.hasImplicitCast(INT64, BOOL));
    assertEquals(false, CastRules.hasImplicitCast(STRING, INT64));
    assertEquals(true, CastRules.hasImplicitCast(DOUBLE, INT64));
  }
}
