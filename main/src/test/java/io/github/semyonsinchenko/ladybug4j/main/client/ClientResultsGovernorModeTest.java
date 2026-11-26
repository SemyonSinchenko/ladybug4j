package io.github.semyonsinchenko.ladybug4j.main.client;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryPool;
import io.github.semyonsinchenko.ladybug4j.common.memory.SegmentLifetimeMode;
import io.github.semyonsinchenko.ladybug4j.main.Connection;
import io.github.semyonsinchenko.ladybug4j.main.Database;
import io.github.semyonsinchenko.ladybug4j.main.DatabaseOptions;
import io.github.semyonsinchenko.ladybug4j.main.QueryResult;
import io.github.semyonsinchenko.ladybug4j.main.TestDatabases;
import io.github.semyonsinchenko.ladybug4j.main.testing.NativeFixtures;
import io.github.semyonsinchenko.ladybug4j.processor.ResultBatch;
import io.github.semyonsinchenko.ladybug4j.processor.ResultHolder;
import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Requirement "Query execution uses a region by default" (common/vector-memory, change 135.20): the
 * governors of client results, of a query result and of a session-table export, use the
 * result-stream region mode, never the execution-region mode, while the execution's own governor
 * uses the execution region.
 */
class ClientResultsGovernorModeTest {

  private static final String QUERY = "MATCH (p:Person) RETURN p.ID, p.firstName";

  @Test
  @Timeout(120)
  void theResultGovernorIsAStreamRegionWhileTheExecutionGovernorIsAnExecutionRegion() {
    DatabaseOptions options = TestDatabases.options(2, 1L << 30, Duration.ofSeconds(20));
    assertTrue(options.execution().executionRegion(), "the default execution uses a region");
    try (Database database = Database.open(NativeFixtures.benchmarkDatabase(), options);
        Connection connection = database.connect();
        QueryResult result = connection.query(QUERY)) {
      MemoryGovernor results = result.holder().governor();
      assertEquals(MemoryPool.CLIENT_RESULTS, results.holder().pool());
      long rows = 0;
      for (ResultBatch batch = result.next(); batch != null; batch = result.next()) {
        assertEquals(SegmentLifetimeMode.RESULT_STREAM_REGION, results.segmentLifetimeMode());
        assertNull(results.region(), "the result governor has no execution region");
        assertNotNull(results.resultRegion());
        rows += batch.rowCount();
        batch.close();
      }
      assertTrue(rows > 0);
      assertTrue(result.awaitProductionEnded(Duration.ofSeconds(30).toNanos()));
      assertNotNull(
          result.profile().executionMemory().region(),
          "the execution's governor ran in the execution-region mode");
    }
  }

  @Test
  void aSessionTableExportGovernorIsAStreamRegion() {
    DatabaseOptions options = TestDatabases.options(2, 1L << 30, Duration.ofSeconds(20));
    try (Database database = Database.open(NativeFixtures.benchmarkDatabase(), options)) {
      ResultHolder holder = ArrowExport.openHolder(database.memory(), "export test");
      try {
        assertEquals(MemoryPool.CLIENT_RESULTS, holder.governor().holder().pool());
        assertEquals(
            SegmentLifetimeMode.RESULT_STREAM_REGION, holder.governor().segmentLifetimeMode());
        assertNull(holder.governor().region());
        assertNotNull(holder.governor().resultRegion());
      } finally {
        holder.release();
      }
    }
  }
}
