package io.github.semyonsinchenko.ladybug4j.main.planner;

import static io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog.property;
import static org.junit.jupiter.api.Assertions.assertEquals;

import io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.optimizer.estimate.PlannerStatistics;
import io.github.semyonsinchenko.ladybug4j.optimizer.estimate.PlannerStatistics.DirectionStatistics;
import io.github.semyonsinchenko.ladybug4j.optimizer.estimate.PlannerStatistics.DistinctValues;
import io.github.semyonsinchenko.ladybug4j.optimizer.estimate.PlannerStatistics.NodeTableStatistics;
import io.github.semyonsinchenko.ladybug4j.optimizer.estimate.PlannerStatistics.PrimaryKeyIndex;
import io.github.semyonsinchenko.ladybug4j.optimizer.estimate.PlannerStatistics.RelGroupStatistics;
import io.github.semyonsinchenko.ladybug4j.optimizer.estimate.PlannerStatistics.StatisticsSource;
import io.github.semyonsinchenko.ladybug4j.optimizer.estimate.PlannerStatistics.ValueRange;
import io.github.semyonsinchenko.ladybug4j.planner.plan.IndexAccessMode;
import io.github.semyonsinchenko.ladybug4j.processor.testing.InMemoryStorage;
import io.github.semyonsinchenko.ladybug4j.storage.InMemoryTables;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class InMemoryStatisticsTest {

  @Test
  void statisticsAreExactAndMeasured() {
    TestCatalog schema =
        new TestCatalog()
            .node(
                "City",
                "id",
                property("id", LogicalTypeId.INT64),
                property("country", LogicalTypeId.STRING))
            .rel("Road", "City", "City", property("km", LogicalTypeId.INT64));
    InMemoryStorage storage =
        InMemoryStorage.of(
            InMemoryTables.builder(schema)
                .column("City", "id", 10L, 20L, 30L, 40L, 50L, 60L)
                .column("City", "country", "fr", "de", "fr", null, "it", "es")
                .deleted("City", 5)
                .edge("Road", 0, 1, 1L)
                .edge("Road", 0, 2, 2L)
                .edge("Road", 0, 3, 3L)
                .edge("Road", 0, 4, 4L)
                .edge("Road", 1, 0, 5L)
                .edge("Road", 2, 0, 6L)
                .edge("Road", 2, 1, 7L)
                .deletedEdges("Road", 6)
                .build());
    PlannerStatistics statistics = InMemoryStatistics.of(storage);
    NodeTableStatistics city = statistics.nodeTables().get(0L);
    assertEquals(5, city.cardinality());
    assertEquals(DistinctValues.estimated(5), city.distinctValues().get(0));
    assertEquals(DistinctValues.estimated(3), city.distinctValues().get(1));
    assertEquals(new ValueRange(10, 50), city.ranges().get(0));
    assertEquals(null, city.ranges().get(1));
    assertEquals(PrimaryKeyIndex.of(IndexAccessMode.REBUILT), city.primaryKey());
    assertEquals(StatisticsSource.NATIVE, city.source());
    RelGroupStatistics road = statistics.relGroups().get(2L);
    assertEquals(Optional.of(new DirectionStatistics(6, 3, 4)), road.forward());
    assertEquals(Optional.of(new DirectionStatistics(6, 5, 2)), road.backward());
    assertEquals(StatisticsSource.NATIVE, road.source());
    for (DistinctValues values : city.distinctValues().values()) {
      assertEquals(StatisticsSource.NATIVE, values.source(), "no heuristic distinct count");
    }
  }

  @Test
  void aTableWithoutAPrimaryKeyIndexReportsAScan() {
    TestCatalog schema = new TestCatalog().node("N", "id", property("id", LogicalTypeId.INT64));
    InMemoryStorage storage =
        InMemoryStorage.of(
            InMemoryTables.builder(schema)
                .column("N", "id", 1L)
                .withoutPrimaryKeyIndex("N")
                .build());
    assertEquals(
        Optional.empty(), InMemoryStatistics.of(storage).nodeTables().get(0L).primaryKey().mode());
  }
}
