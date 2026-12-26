package io.github.semyonsinchenko.ladybug4j.main;

import static org.junit.jupiter.api.Assertions.assertEquals;

import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundStatement;
import io.github.semyonsinchenko.ladybug4j.catalog.CatalogEntry;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.main.planner.OptimizerFixtureDatabase;
import io.github.semyonsinchenko.ladybug4j.main.testing.NativeFixtures;
import io.github.semyonsinchenko.ladybug4j.optimizer.estimate.PlannerStatistics;
import io.github.semyonsinchenko.ladybug4j.optimizer.estimate.PlannerStatistics.DirectionStatistics;
import io.github.semyonsinchenko.ladybug4j.optimizer.estimate.PlannerStatistics.DistinctValues;
import io.github.semyonsinchenko.ladybug4j.optimizer.estimate.PlannerStatistics.NodeTableStatistics;
import io.github.semyonsinchenko.ladybug4j.optimizer.estimate.PlannerStatistics.RelGroupStatistics;
import io.github.semyonsinchenko.ladybug4j.optimizer.estimate.PlannerStatistics.StatisticsSource;
import io.github.semyonsinchenko.ladybug4j.planner.plan.IndexAccessMode;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Statistics of the optimizer fixture database through {@link PlannerStatisticsCollector}, read
 * from its native node columns and CSR degrees: row counts, distinct counts, and per-direction
 * relationship counts equal the native oracle's in the fixture manifest.
 */
class PlannerStatisticsNativeOracleTest {

  private MemoryScope scope;
  private MemoryGovernor governor;
  private OptimizerFixtureDatabase database;

  @BeforeEach
  void open() {
    scope = MemoryScope.create("statistics-collector", ScopeRole.QUERY);
    governor = new MemoryGovernor(256L << 20, new MemoryMetrics());
    database = NativeFixtures.optimizerDatabase(governor, scope);
  }

  @AfterEach
  void close() {
    database.close();
    scope.close();
  }

  private CatalogEntry table(String name) {
    return database.snapshot.catalog().tableByName(name);
  }

  @SuppressWarnings("unchecked")
  @Test
  void statisticsReproduceTheNativeOracle() {
    Map<String, Object> facts =
        OptimizerFixtureDatabase.object(NativeFixtures.optimizerManifest(), "database");
    Map<String, Object> nodes = (Map<String, Object>) facts.get("nodeTables");
    for (String name : nodes.keySet()) {
      BoundStatement statement = database.bind("MATCH (n:" + name + ") RETURN n.ID");
      PlannerStatistics statistics = database.collector.collect(statement);
      CatalogEntry entry = table(name);
      NodeTableStatistics stats = statistics.nodeTables().get(entry.oid().value());
      Map<String, Object> expected = (Map<String, Object>) nodes.get(name);
      assertEquals(((Number) expected.get("rows")).longValue(), stats.cardinality(), name);
      assertEquals(StatisticsSource.NATIVE, stats.source());
      assertEquals(Optional.of(IndexAccessMode.NATIVE), stats.primaryKey().mode(), name);
      Map<String, Object> distinct = (Map<String, Object>) expected.get("distinctValues");
      CatalogEntry.NodeTablePayload payload = (CatalogEntry.NodeTablePayload) entry.payload();
      for (CatalogEntry.PropertyDefinition definition : payload.properties().definitions()) {
        assertEquals(
            DistinctValues.estimated(((Number) distinct.get(definition.name())).longValue()),
            stats.distinctValues().get(definition.propertyId()),
            name + "." + definition.name());
      }
    }
    Map<String, Object> rels = (Map<String, Object>) facts.get("relationships");
    for (String name : rels.keySet()) {
      Map<String, Object> expected = (Map<String, Object>) rels.get(name);
      BoundStatement statement =
          database.bind(
              "MATCH (a:%s)-[r:%s]->(b:%s) RETURN COUNT(*)"
                  .formatted(expected.get("src"), name, expected.get("dst")));
      RelGroupStatistics stats =
          database.collector.collect(statement).relGroups().get(table(name).oid().value());
      assertEquals(StatisticsSource.NATIVE, stats.source());
      for (String direction : List.of("fwd", "bwd")) {
        Map<String, Object> facts2 =
            OptimizerFixtureDatabase.object(expected, "directions", direction);
        DirectionStatistics actual =
            (direction.equals("fwd") ? stats.forward() : stats.backward()).orElseThrow();
        assertEquals(
            new DirectionStatistics(
                ((Number) facts2.get("numRows")).longValue(),
                ((Number) facts2.get("numActiveBoundNodes")).longValue(),
                ((Number) facts2.get("maxDegree")).longValue()),
            actual,
            name + " " + direction);
        assertEquals(facts2.get("boundKeysUnique"), actual.boundKeysUnique());
      }
    }
    assertEquals(1, database.file.outstandingLeases(), "only the page cache's lease");
    assertEquals(0, database.pageCache.status().outstandingPins());
    assertEquals(List.of(), database.file.drainLeakReports());
  }
}
