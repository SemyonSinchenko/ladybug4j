package io.github.semyonsinchenko.ladybug4j.main;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.RegionFallback;
import io.github.semyonsinchenko.ladybug4j.main.testing.NativeFixtures;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalOperator;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalPlan;
import io.github.semyonsinchenko.ladybug4j.processor.Pipeline;
import io.github.semyonsinchenko.ladybug4j.processor.QueryProfile;
import io.github.semyonsinchenko.ladybug4j.processor.ResultBatch;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import jdk.jfr.Recording;
import jdk.jfr.consumer.RecordedEvent;
import jdk.jfr.consumer.RecordingFile;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * Scenario "Owners per execution" (change 104.5): a warm prepared two-hop query returning a few
 * rows, and a warm grouped aggregate over a few groups, create at most {@link
 * Connection#EXECUTION_OWNERS_PER_OPERATOR} native memory owners per plan operator per execution.
 * In the default execution-region mode (change 124.8) they are counted by the owner allocations the
 * profile records, and the execution creates and closes one arena plus one per owner excluded from
 * the region. With one arena per owner they are counted by the arena creations of the query
 * governor that the {@code ladybug4j.Query} event records.
 */
class ExecutionOwnerBudgetTest {

  private static final String TWO_HOP =
      "MATCH (a:Person)-[:knows]->(b:Person)-[:knows]->(c:Person) WHERE a.ID = 1000034 RETURN c.ID";
  private static final String GROUPED =
      "MATCH (a:Person)-[:knows]->(b:Person) WHERE a.ID = 1000034 RETURN b.gender, count(*)";
  private static final int WARMUP = 500;
  private static final int EXECUTIONS = 50;

  @Test
  @Timeout(300)
  void aWarmShortQueryStaysWithinTheOwnerAllowance(@TempDir Path dir) throws Exception {
    assertWithinAllowance(TWO_HOP, dir);
  }

  @Test
  @Timeout(300)
  void aWarmGroupedAggregateStaysWithinTheOwnerAllowance(@TempDir Path dir) throws Exception {
    assertWithinAllowance(GROUPED, dir);
  }

  @Test
  @Timeout(300)
  void aWarmShortQueryInARegionOpensOneArenaPerExecution() {
    assertRegionWithinAllowance(TWO_HOP);
  }

  @Test
  @Timeout(300)
  void aWarmGroupedAggregateInARegionOpensOneArenaPerExecution() {
    assertRegionWithinAllowance(GROUPED);
  }

  private static void assertRegionWithinAllowance(String query) {
    DatabaseOptions options = TestDatabases.options(1, 1L << 30, Duration.ofSeconds(20));
    try (Database database = Database.open(NativeFixtures.benchmarkDatabase(), options);
        Connection connection = database.connect()) {
      PreparedStatement statement = connection.prepare(query);
      int operators = operatorCount(statement.plan());
      long allowance = Connection.EXECUTION_OWNERS_PER_OPERATOR * operators;
      for (int i = 0; i < WARMUP; i++) {
        drain(connection, statement);
      }
      for (int i = 0; i < EXECUTIONS; i++) {
        QueryProfile.ExecutionMemory memory = drainForMemory(connection, statement);
        MemoryMetrics.RegionSnapshot region = memory.region();
        long excluded = 0;
        for (RegionFallback reason : RegionFallback.values()) {
          excluded += region.fallbacks(reason);
        }
        assertTrue(
            memory.ownersAllocated() <= allowance,
            "owners " + memory.ownersAllocated() + "; allowance " + allowance);
        assertTrue(region.chunks() > 0, "the execution allocated from its region");
        assertEquals(1 + excluded, memory.arenasCreated(), "one arena plus the excluded owners");
        assertEquals(memory.arenasCreated(), memory.arenasClosed());
        assertEquals(0, region.closedUnreleasedBytes());
      }
    }
  }

  private static QueryProfile.ExecutionMemory drainForMemory(
      Connection connection, PreparedStatement statement) {
    try (QueryResult result = connection.execute(statement)) {
      for (ResultBatch batch = result.next(); batch != null; batch = result.next()) {
        batch.close();
      }
      assertTrue(result.awaitProductionEnded(Duration.ofSeconds(30).toNanos()));
      return result.profile().executionMemory();
    }
  }

  private static void assertWithinAllowance(String query, Path dir) throws Exception {
    DatabaseOptions options = TestDatabases.options(1, 1L << 30, Duration.ofSeconds(20));
    options = options.withExecution(options.execution().withExecutionRegion(false));
    try (Database database = Database.open(NativeFixtures.benchmarkDatabase(), options);
        Connection connection = database.connect()) {
      PreparedStatement statement = connection.prepare(query);
      long rows = drain(connection, statement);
      assertTrue(rows > 0 && rows < 100, "a few rows, got " + rows);
      int operators = operatorCount(statement.plan());
      for (int i = 0; i < WARMUP; i++) {
        drain(connection, statement);
      }
      Path file = dir.resolve("owners.jfr");
      try (Recording recording = new Recording()) {
        recording.enable("ladybug4j.Query");
        recording.start();
        for (int i = 0; i < EXECUTIONS; i++) {
          drain(connection, statement);
        }
        recording.stop();
        recording.dump(file);
      }
      List<Long> arenas = new ArrayList<>();
      for (RecordedEvent event : RecordingFile.readAllEvents(file)) {
        if (event.getEventType().getName().equals("ladybug4j.Query")) {
          arenas.add(event.getLong("arenasCreated"));
        }
      }
      Files.deleteIfExists(file);
      assertEquals(EXECUTIONS, arenas.size(), "one event per execution");
      long allowance = Connection.EXECUTION_OWNERS_PER_OPERATOR * operators;
      long worst = arenas.stream().mapToLong(Long::longValue).max().orElseThrow();
      assertTrue(
          worst <= allowance,
          "arena creations per execution "
              + arenas
              + " over "
              + operators
              + " operators; allowance "
              + allowance);
    }
  }

  private static long drain(Connection connection, PreparedStatement statement) {
    long rows = 0;
    try (QueryResult result = connection.execute(statement)) {
      for (ResultBatch batch = result.next(); batch != null; batch = result.next()) {
        rows += batch.rowCount();
        batch.close();
      }
    }
    return rows;
  }

  /** The distinct physical operators of every pipeline; a sink shared by two counts once. */
  private static int operatorCount(PhysicalPlan plan) {
    Map<PhysicalOperator, Boolean> seen = new IdentityHashMap<>();
    for (Pipeline pipeline : plan.pipelines()) {
      for (PhysicalOperator operator : pipeline.operators()) {
        seen.put(operator, Boolean.TRUE);
      }
    }
    return seen.size();
  }
}
