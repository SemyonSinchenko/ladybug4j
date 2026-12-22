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
import io.github.semyonsinchenko.ladybug4j.processor.testing.InMemoryStorage;
import io.github.semyonsinchenko.ladybug4j.storage.ColumnPredicate;
import io.github.semyonsinchenko.ladybug4j.storage.ColumnPredicateSet;
import io.github.semyonsinchenko.ladybug4j.storage.InMemoryTables;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * The zone-map hints the physical mapper builds: a property compared with a constant of its exact
 * type pushes one column predicate in the statistics' value domain, a literal cast to the
 * property's type included; a cast of the property, a {@code UINT128} property and a comparison of
 * two properties push none.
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
                property("u", LogicalTypeId.UINT128));
    InMemoryTables.Builder tables = InMemoryTables.builder(catalog);
    for (String column : List.of("id", "seq", "seen", "f", "level", "balance", "risk", "u")) {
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
  void castPropertiesPlaceholderStatisticsAndPropertyPairsPushNothing() {
    for (String where : List.of("n.balance > 100", "n.risk < 5", "n.u > 5", "n.seen < n.f")) {
      assertTrue(pushed(where).isEmpty(), where + " pushed " + pushed(where));
    }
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
