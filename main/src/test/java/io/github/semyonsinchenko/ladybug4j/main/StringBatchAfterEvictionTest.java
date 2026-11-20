package io.github.semyonsinchenko.ladybug4j.main;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryPool;
import io.github.semyonsinchenko.ladybug4j.processor.ResultBatch;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Requirement "Measured string decode strategy" (storage/native-node-scan), scenario "Batch
 * outlives the pages": string batches own their bytes, so evicting the pages they were decoded from
 * and reusing the freed frames for other pages changes none of their values.
 */
class StringBatchAfterEvictionTest {

  private static final String STRINGS = "MATCH (p:Person) RETURN p.ID, p.firstName, p.lastName";
  private static final List<String> OTHER_PAGES =
      List.of("MATCH (o:Organisation) RETURN o.name", "MATCH (t:Tag) RETURN t.name");

  @Test
  @Timeout(120)
  void stringBatchesReadTheirValuesAfterTheirPagesAreEvicted() {
    DatabaseOptions options = TestDatabases.options(1, 1L << 30, Duration.ofSeconds(20));
    try (Database database = Database.open(TestDatabases.benchmark(), options);
        Connection connection = database.connect()) {
      List<String> expected = new ArrayList<>();
      try (QueryResult result = connection.query(STRINGS)) {
        for (ResultBatch batch = result.next(); batch != null; batch = result.next()) {
          for (int row = 0; row < batch.rowCount(); row++) {
            expected.add(render(batch, row));
          }
          batch.close();
        }
      }
      assertTrue(expected.size() > 1, "the table has rows");

      database.pageCache().evict(MemoryPool.PAGE_CACHE, Long.MAX_VALUE);
      long loadsBefore = database.pageCacheStatus().loads();
      List<ResultBatch> held = new ArrayList<>();
      try {
        try (QueryResult result = connection.query(STRINGS)) {
          for (ResultBatch batch = result.next(); batch != null; batch = result.next()) {
            held.add(batch);
          }
          assertTrue(result.awaitProductionEnded(Duration.ofSeconds(30).toNanos()));
        }
        assertTrue(
            database.pageCacheStatus().loads() > loadsBefore,
            "the held batches were decoded from pages read through the cache");
        assertEquals(0, database.pageCacheStatus().outstandingPins());
        database.pageCache().evict(MemoryPool.PAGE_CACHE, Long.MAX_VALUE);
        assertEquals(0, database.pageCacheStatus().residentFrames(), "every page was evicted");

        // Refill the cache with other pages so freed frames hold different bytes.
        for (String query : OTHER_PAGES) {
          try (QueryResult other = connection.query(query)) {
            for (ResultBatch batch = other.next(); batch != null; batch = other.next()) {
              batch.close();
            }
          }
        }
        assertTrue(database.pageCacheStatus().residentFrames() > 0, "other pages were loaded");

        int row = 0;
        for (ResultBatch batch : held) {
          for (int i = 0; i < batch.rowCount(); i++) {
            assertEquals(expected.get(row), render(batch, i), "row " + row);
            row++;
          }
        }
        assertEquals(expected.size(), row);
      } finally {
        for (ResultBatch batch : held) {
          batch.close();
        }
      }
    }
  }

  private static String render(ResultBatch batch, int row) {
    StringBuilder text = new StringBuilder().append(batch.getLong(row, 0));
    for (int column = 1; column < batch.columnCount(); column++) {
      text.append('|').append(batch.isNull(row, column) ? "null" : batch.getString(row, column));
    }
    return text.toString();
  }
}
