package io.github.semyonsinchenko.ladybug4j.main;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.binder.BoundStatement;
import io.github.semyonsinchenko.ladybug4j.catalog.CatalogEntry;
import io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatException;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.main.planner.OptimizerFixtureDatabase;
import io.github.semyonsinchenko.ladybug4j.optimizer.PlannerStatistics;
import io.github.semyonsinchenko.ladybug4j.optimizer.PlannerStatistics.DirectionStatistics;
import io.github.semyonsinchenko.ladybug4j.optimizer.PlannerStatistics.NodeTableStatistics;
import io.github.semyonsinchenko.ladybug4j.optimizer.PlannerStatistics.RelGroupStatistics;
import io.github.semyonsinchenko.ladybug4j.optimizer.PlannerStatistics.StatisticsSource;
import io.github.semyonsinchenko.ladybug4j.planner.IndexAccessMode;
import io.github.semyonsinchenko.ladybug4j.storage.StorageMetadata;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.concurrent.CancellationException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Statistics of the optimizer fixture database through {@link PlannerStatisticsCollector} (task
 * 4.4): counts equal the native oracle's, each table is collected once per open database, and
 * leases and governor reservations return to their baseline on success, failure, and cancellation.
 */
class PlannerStatisticsCollectorTest {

  private MemoryScope scope;
  private MemoryGovernor governor;
  private OptimizerFixtureDatabase database;

  @BeforeEach
  void open() {
    scope = MemoryScope.create("statistics-collector", ScopeRole.QUERY);
    governor = new MemoryGovernor(256L << 20, new MemoryMetrics());
    database = OptimizerFixtureDatabase.open(governor, scope);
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
        OptimizerFixtureDatabase.object(OptimizerFixtureDatabase.manifest(), "database");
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
            OptionalLong.of(((Number) distinct.get(definition.name())).longValue()),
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
    assertEquals(0, database.file.outstandingLeases());
  }

  @Test
  void eachTableIsCollectedOncePerOpenDatabase() {
    BoundStatement first =
        database.bind("MATCH (a:Person)-[:knows]->(b:Person) RETURN a.firstName");
    BoundStatement second =
        database.bind("MATCH (a:Person)-[:knows]->(b:Person) WHERE b.ID = 3 RETURN COUNT(*)");
    PlannerStatistics one = database.collector.collect(first);
    assertEquals(2, database.collector.directionPasses(), "knows stores both directions");
    PlannerStatistics two = database.collector.collect(second);
    assertEquals(2, database.collector.directionPasses(), "the second statement reuses them");
    assertEquals(one, two);
    assertEquals(database.collector.snapshotId(), one.snapshotId());
  }

  @Test
  void resourcesReturnToTheirBaselineOnSuccessFailureAndCancellation() {
    long baseline = governor.outstandingBytes();
    BoundStatement statement =
        database.bind("MATCH (a:Person)-[:knows]->(b:Person) RETURN a.firstName");
    database.collector.collect(statement);
    assertEquals(baseline, governor.outstandingBytes(), "success");
    assertEquals(0, database.file.outstandingLeases(), "success");

    List<StorageMetadata.NodeTableStorage> corrupted = new ArrayList<>();
    for (StorageMetadata.NodeTableStorage storage : database.metadata.nodeTables()) {
      if (storage.tableId() != table("Person").oid().value()) {
        corrupted.add(storage);
        continue;
      }
      List<byte[]> registers = new ArrayList<>(storage.stats().hyperLogLogs());
      registers.set(1, new byte[3]);
      corrupted.add(
          new StorageMetadata.NodeTableStorage(
              storage.tableId(),
              storage.nodeGroups(),
              new StorageMetadata.TableStatsMetadata(
                  storage.stats().cardinality(), registers, storage.stats().sourceLocation()),
              storage.indexes(),
              storage.sourceLocation()));
    }
    StorageMetadata metadata =
        new StorageMetadata(
            corrupted,
            database.metadata.relGroups(),
            database.metadata.pageManagerFreeRanges(),
            database.metadata.pageManagerOffset(),
            database.metadata.consumedBytes());
    PlannerStatisticsCollector broken =
        new PlannerStatisticsCollector(
            database.file,
            database.snapshot.catalog(),
            metadata,
            database.nodeTables,
            database.relGroups,
            database.collector.snapshotId(),
            governor,
            scope);
    FormatException failure = assertThrows(FormatException.class, () -> broken.collect(statement));
    assertTrue(failure.getMessage().contains("Person."), failure.getMessage());
    assertThrows(FormatException.class, () -> broken.collect(statement), "nothing was published");
    assertEquals(baseline, governor.outstandingBytes(), "failure");
    assertEquals(0, database.file.outstandingLeases(), "failure");

    PlannerStatisticsCollector fresh =
        new PlannerStatisticsCollector(
            database.file,
            database.snapshot.catalog(),
            database.metadata,
            database.nodeTables,
            database.relGroups,
            database.collector.snapshotId(),
            governor,
            scope);
    Thread.currentThread().interrupt();
    try {
      assertThrows(CancellationException.class, () -> fresh.collect(statement));
    } finally {
      Thread.interrupted();
    }
    assertEquals(baseline, governor.outstandingBytes(), "cancellation");
    assertEquals(0, database.file.outstandingLeases(), "cancellation");
    assertEquals(
        database.collector.collect(statement),
        fresh.collect(statement),
        "the cancelled collection published nothing partial");
  }
}
