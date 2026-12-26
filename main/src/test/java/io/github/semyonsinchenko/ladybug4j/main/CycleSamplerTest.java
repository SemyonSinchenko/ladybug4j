package io.github.semyonsinchenko.ladybug4j.main;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundMatchClause;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundRegularQuery;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundStatement;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.testing.AllocationBudget;
import io.github.semyonsinchenko.ladybug4j.main.planner.OptimizerFixtureDatabase;
import io.github.semyonsinchenko.ladybug4j.main.testing.NativeFixtures;
import io.github.semyonsinchenko.ladybug4j.optimizer.CycleShape;
import io.github.semyonsinchenko.ladybug4j.optimizer.estimate.PlannerStatistics;
import io.github.semyonsinchenko.ladybug4j.storage.spi.ReadSnapshot;
import java.util.List;
import java.util.Map;
import java.util.OptionalDouble;
import java.util.concurrent.CancellationException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Sampled cycle counts of the benchmark fixture database (derived structures spec "Planner
 * statistics lifetime", optimizer rules spec "Closure-sample join-order estimates"): a sample that
 * covers its start table counts exactly, a partial sample is deterministic, counts are collected
 * once per shape and only when read, and a sample allocates nothing per start node or path and
 * returns every reservation.
 */
@Timeout(120)
class CycleSamplerTest {

  private static final String REPLY_TO_OWN_POST =
      "MATCH (c:Comment)-[:commentHasCreator]->(p:Person),"
          + " (c)-[:replyOfPost]->(m:Post)-[:postHasCreator]->(p)";
  private static final String TRIANGLE =
      "MATCH (a:Person)-[:knows]->(b:Person)-[:knows]->(c:Person)-[:knows]->(a)";
  private static final String LIKED_FRIEND_POST =
      "MATCH (a:Person)-[:knows]->(b:Person)<-[:postHasCreator]-(m:Post)<-[:likePost]-(a)";

  private MemoryScope scope;
  private MemoryGovernor governor;
  private OptimizerFixtureDatabase database;

  @BeforeEach
  void open() {
    scope = MemoryScope.create("cycle-sampler", ScopeRole.QUERY);
    governor = new MemoryGovernor(256L << 20, new MemoryMetrics());
    database = NativeFixtures.optimizerDatabase(governor, scope);
  }

  @AfterEach
  void close() {
    database.close();
    scope.close();
  }

  private PlannerStatisticsCollector collector(boolean cycleCounts) {
    return new PlannerStatisticsCollector(
        database.file,
        database.snapshot.catalog(),
        database.metadata,
        database.nodeTables,
        database.relGroups,
        database.collector.snapshotId(),
        governor,
        scope,
        false,
        cycleCounts);
  }

  private static long count(String pattern) {
    try (Database opened = Database.open(NativeFixtures.benchmarkDatabase());
        Connection connection = opened.connect();
        QueryResults.Rows rows =
            QueryResults.materialize(connection.query(pattern + " RETURN count(*)"))) {
      return rows.getLong(0, 0);
    }
  }

  private CycleShape shape(String pattern) {
    BoundStatement statement = database.bind(pattern + " RETURN 1");
    BoundRegularQuery query = (BoundRegularQuery) statement;
    BoundMatchClause match =
        (BoundMatchClause)
            query.singleQueries().getFirst().queryParts().getFirst().readingClauses().getFirst();
    List<CycleShape.Cycle> cycles = CycleShape.cyclesOf(match.collection().graphs().getFirst());
    assertEquals(1, cycles.size(), pattern);
    return CycleShape.of(cycles.getFirst()).orElseThrow();
  }

  @Test
  void aSampleCoveringItsStartTableCountsExactly() {
    PlannerStatisticsCollector collector = collector(true);
    long baseline = governor.outstandingBytes();
    for (String pattern : List.of(REPLY_TO_OWN_POST, TRIANGLE, LIKED_FRIEND_POST)) {
      PlannerStatistics statistics = collector.collect(database.bind(pattern + " RETURN 1"));
      double expected = count(pattern);
      assertTrue(expected > 0, pattern + " has matches in the fixture");
      assertEquals(Map.of(shape(pattern).key(), expected), statistics.cycleCounts(), pattern);
    }
    assertEquals(baseline, governor.outstandingBytes(), "nothing is held after a sample");
  }

  @Test
  void cycleCountsAreSampledOncePerShapeAndOnlyWhenRead() {
    PlannerStatisticsCollector off = collector(false);
    assertEquals(Map.of(), off.collect(database.bind(TRIANGLE + " RETURN a.ID")).cycleCounts());
    assertEquals(0, off.cyclePasses());

    PlannerStatisticsCollector on = collector(true);
    PlannerStatistics first = on.collect(database.bind(TRIANGLE + " RETURN a.ID"));
    // The same triangle written from another node and direction is the same shape.
    PlannerStatistics second =
        on.collect(
            database.bind(
                "MATCH (x:Person)<-[:knows]-(y:Person)<-[:knows]-(z:Person)<-[:knows]-(x)"
                    + " WHERE x.ID = 3 RETURN count(*)"));
    assertEquals(1, on.cyclePasses());
    assertEquals(first.cycleCounts(), second.cycleCounts());
  }

  @Test
  void aPartialSampleIsDeterministic() {
    CycleShape triangle = shape(TRIANGLE);
    PlannerStatistics statistics = collector(false).collect(database.bind(TRIANGLE + " RETURN 1"));
    OptionalDouble once = sample(triangle, statistics, 40, 7);
    assertTrue(once.isPresent());
    assertEquals(once, sample(triangle, statistics, 40, 7));
    // Covering the 250 persons, the count is exact whatever the seed.
    assertEquals(OptionalDouble.of(count(TRIANGLE)), sample(triangle, statistics, 250, 11));
  }

  @Test
  void aClosedScopeCancelsTheSample() {
    CycleShape triangle = shape(TRIANGLE);
    PlannerStatistics statistics = collector(false).collect(database.bind(TRIANGLE + " RETURN 1"));
    MemoryScope closed = MemoryScope.create("closed", ScopeRole.QUERY);
    closed.close();
    long baseline = governor.outstandingBytes();
    assertThrows(
        CancellationException.class,
        () ->
            CycleSampler.count(
                triangle,
                database.relGroups,
                statistics.nodeTables(),
                statistics.relGroups(),
                1,
                database.file.acquireReadSnapshot(),
                governor,
                closed));
    assertEquals(baseline, governor.outstandingBytes());
  }

  /**
   * A sample allocates its scan states, chunks and scratch once per call: in blocks of 20 start
   * nodes, 60 and 180 start nodes of the reply cycle allocate alike within a few objects, so
   * nothing is allocated per start node, per path or per block.
   */
  @Tag(AllocationBudget.TAG)
  @Test
  @Timeout(300)
  void aSampleAllocatesNothingPerStartNode() {
    CycleShape reply = shape(REPLY_TO_OWN_POST);
    PlannerStatistics statistics =
        collector(false).collect(database.bind(REPLY_TO_OWN_POST + " RETURN 1"));
    long small = sampleBytes(reply, statistics, 60);
    long large = sampleBytes(reply, statistics, 180);
    assertTrue(
        large - small <= 128,
        "cycle sample allocates per start node: "
            + small
            + " bytes per sample of 60 start nodes, "
            + large
            + " of 180 (tolerance 128)");
  }

  private long sampleBytes(CycleShape shape, PlannerStatistics statistics, int startNodes) {
    return AllocationBudget.bytesPerIteration(
        2_000, 200, () -> sample(shape, statistics, startNodes, 3, 20));
  }

  private OptionalDouble sample(
      CycleShape shape, PlannerStatistics statistics, int startNodes, long seed) {
    return sample(shape, statistics, startNodes, seed, 2048);
  }

  private OptionalDouble sample(
      CycleShape shape, PlannerStatistics statistics, int startNodes, long seed, int maxBlock) {
    ReadSnapshot snapshot = database.file.acquireReadSnapshot();
    return CycleSampler.count(
        shape,
        database.relGroups,
        statistics.nodeTables(),
        statistics.relGroups(),
        seed,
        startNodes,
        CycleSampler.PATH_BUDGET,
        maxBlock,
        snapshot,
        governor,
        scope);
  }
}
