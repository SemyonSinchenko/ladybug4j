package io.github.semyonsinchenko.ladybug4j.processor;

import static io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog.property;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.main.planner.InMemoryQueries;
import io.github.semyonsinchenko.ladybug4j.main.planner.InMemoryStatistics;
import io.github.semyonsinchenko.ladybug4j.processor.scan.ScanNodeTable;
import io.github.semyonsinchenko.ladybug4j.processor.testing.InMemoryStorage;
import io.github.semyonsinchenko.ladybug4j.storage.InMemoryTables;
import io.github.semyonsinchenko.ladybug4j.storage.model.ColumnPredicate;
import io.github.semyonsinchenko.ladybug4j.storage.model.ColumnPredicateSet;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * The zone-map hints the physical mapper builds: a property compared with a constant of its exact
 * type pushes one column predicate in the statistics' value domain, a literal cast to the
 * property's type included; so does a property under a widening cast, with the constant cast back
 * and the operator adjusted where that rounds, unless the constant does not fit the property's
 * type. A {@code UINT64} or {@code UINT128} property and a comparison of two properties push none.
 */
class ZoneMapHintMappingTest {

  private static final InMemoryStorage STORAGE = storage();

  private static InMemoryStorage storage() {
    TestCatalog catalog =
        new TestCatalog()
            .node(
                "N",
                "id",
                property("id", LogicalTypeId.INT64),
                property("seq", LogicalTypeId.INT128),
                property("seen", LogicalTypeId.DOUBLE),
                property("f", LogicalTypeId.FLOAT),
                property("level", LogicalType.decimal(38, 3)),
                property("balance", LogicalType.decimal(18, 2)),
                property("risk", LogicalTypeId.INT32),
                property("u", LogicalTypeId.UINT128),
                property("small", LogicalTypeId.INT16),
                property("tiny", LogicalTypeId.UINT8),
                property("count", LogicalTypeId.UINT32),
                property("huge", LogicalTypeId.UINT64),
                property("short", LogicalType.decimal(4, 1)));
    InMemoryTables.Builder tables = InMemoryTables.builder(catalog);
    for (String column :
        List.of(
            "id", "seq", "seen", "f", "level", "balance", "risk", "u", "small", "tiny", "count",
            "huge", "short")) {
      tables.column("N", column, new Object[0]);
    }
    return InMemoryStorage.of(tables.build());
  }

  @Test
  void aConstantOfThePropertysTypePushesInItsStatisticsDomain() {
    ColumnPredicate seq = only("n.seq < 2000");
    assertEquals(ColumnPredicate.Domain.WIDE, seq.domain());
    assertEquals(2000, seq.constant());
    assertEquals(0, seq.constantHigh());
    ColumnPredicate big = only("n.seq >= -200000000000000000000000");
    assertEquals(ColumnPredicate.Domain.WIDE, big.domain());
    assertEquals(-1, big.constantHigh() >> 63, "a negative 128-bit constant keeps its sign");
    ColumnPredicate seenInteger = only("n.seen < 1000");
    assertEquals(ColumnPredicate.Domain.FLOATING, seenInteger.domain());
    assertEquals(1000.0, seenInteger.floatingConstant());
    ColumnPredicate seenFlipped = only("1000.5 > n.seen");
    assertEquals(ColumnPredicate.LESS_THAN, seenFlipped.expressionType());
    assertEquals(1000.5, seenFlipped.floatingConstant());
    ColumnPredicate floating = only("n.f <= CAST(1.5 AS FLOAT)");
    assertEquals(ColumnPredicate.Domain.FLOATING, floating.domain());
    assertEquals(1.5, floating.floatingConstant());
    ColumnPredicate level = only("n.level < CAST(2000 AS DECIMAL(38, 3))");
    assertEquals(ColumnPredicate.Domain.WIDE, level.domain());
    assertEquals(2_000_000, level.constant(), "the unscaled value at the column's scale");
    ColumnPredicate balance = only("n.balance = CAST(12.5 AS DECIMAL(18, 2))");
    assertEquals(ColumnPredicate.Domain.INTEGER, balance.domain());
    assertEquals(1250, balance.constant());
  }

  @Test
  void placeholderStatisticsAndPropertyPairsPushNothing() {
    for (String where : List.of("n.u > 5", "n.seen < n.f")) {
      assertTrue(pushed(where).isEmpty(), where + " pushed " + pushed(where));
    }
  }

  @Test
  void aWideningCastOfThePropertyPushesTheConstantCastBack() {
    assertHint("n.risk < 5", ColumnPredicate.LESS_THAN, 5);
    assertHint("5 > n.risk", ColumnPredicate.LESS_THAN, 5);
    assertHint("n.risk >= -2147483648", ColumnPredicate.GREATER_THAN_EQUALS, Integer.MIN_VALUE);
    assertHint("n.small <> 7", ColumnPredicate.NOT_EQUALS, 7);
    assertHint("n.tiny < 200", ColumnPredicate.LESS_THAN, 200);
    assertHint("n.count > 5", ColumnPredicate.GREATER_THAN, 5);
    assertHint("n.id < CAST(5 AS INT128)", ColumnPredicate.LESS_THAN, 5);
    assertHint("n.balance > 100", ColumnPredicate.GREATER_THAN, 10_000);
    assertHint("n.short > 12", ColumnPredicate.GREATER_THAN, 120);
  }

  @Test
  void aConstantWithMoreFractionDigitsRoundsTowardTheOperator() {
    // balance * 10 > 100125 holds exactly when balance > 10012 (unscaled at scale 2).
    assertHint("n.balance > CAST(100.125 AS DECIMAL(10, 3))", ColumnPredicate.GREATER_THAN, 10_012);
    assertHint(
        "n.balance <= CAST(100.125 AS DECIMAL(10, 3))", ColumnPredicate.LESS_THAN_EQUALS, 10_012);
    assertHint("n.balance < CAST(100.125 AS DECIMAL(10, 3))", ColumnPredicate.LESS_THAN, 10_013);
    assertHint(
        "n.balance >= CAST(100.125 AS DECIMAL(10, 3))",
        ColumnPredicate.GREATER_THAN_EQUALS,
        10_013);
    assertHint("n.short > CAST(-1.25 AS DECIMAL(5, 2))", ColumnPredicate.GREATER_THAN, -13);
  }

  @Test
  void aConstantThatDoesNotCastBackPushesNothing() {
    for (String where :
        List.of(
            "n.risk < 5000000000",
            "n.tiny < 300",
            "n.tiny > -1",
            "n.id < 200000000000000000000000",
            "n.short = CAST(1.25 AS DECIMAL(5, 2))",
            "n.short <> CAST(1.25 AS DECIMAL(5, 2))",
            "n.huge > 5",
            "n.risk < 5.5")) {
      assertTrue(pushed(where).isEmpty(), where + " pushed " + pushed(where));
    }
  }

  private static void assertHint(String where, int operator, long constant) {
    ColumnPredicate predicate = only(where);
    assertEquals(ColumnPredicate.Domain.INTEGER, predicate.domain(), where);
    assertEquals(operator, predicate.expressionType(), where);
    assertEquals(constant, predicate.constant(), where);
  }

  private static ColumnPredicate only(String where) {
    List<ColumnPredicate> predicates = pushed(where);
    assertEquals(1, predicates.size(), where + " pushed " + predicates);
    return predicates.getFirst();
  }

  private static List<ColumnPredicate> pushed(String where) {
    PhysicalPlan plan =
        InMemoryQueries.map(
            STORAGE,
            InMemoryStatistics.of(STORAGE),
            "MATCH (n:N) WHERE " + where + " RETURN count(*)");
    ScanNodeTable scan = null;
    for (int id = 0; id < plan.operatorCount(); id++) {
      if (plan.operator(id) instanceof ScanNodeTable found) {
        scan = found;
      }
    }
    assertNotNull(scan, plan.explain());
    List<ColumnPredicate> predicates = new ArrayList<>();
    for (ScanNodeTable.TableScan table : scan.tables()) {
      for (ColumnPredicateSet set : table.predicates().values()) {
        predicates.addAll(set.predicates());
      }
    }
    return predicates;
  }
}
