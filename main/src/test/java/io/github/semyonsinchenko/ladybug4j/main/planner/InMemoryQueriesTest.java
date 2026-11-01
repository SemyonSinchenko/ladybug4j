package io.github.semyonsinchenko.ladybug4j.main.planner;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import io.github.semyonsinchenko.ladybug4j.main.Connection;
import io.github.semyonsinchenko.ladybug4j.main.Database;
import io.github.semyonsinchenko.ladybug4j.main.QueryResults;
import io.github.semyonsinchenko.ladybug4j.main.pipeline.PipelineFixture;
import io.github.semyonsinchenko.ladybug4j.processor.testing.InMemoryStorage;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Drift test of the in-memory query chain: one {@code MATCH}/{@code RETURN} with a filter and an
 * extend returns the same rows through {@code Connection} over the native {@code csr-deletes-db}
 * fixture and through {@link InMemoryQueries} over the same data held in memory.
 */
class InMemoryQueriesTest {

  private static final String QUERY =
      "MATCH (a:del)-[e:dr]->(b:del) WHERE b.id > 3 RETURN a.id, e.w, b.id;";

  private static List<List<Object>> sorted(List<List<Object>> rows) {
    List<List<Object>> copy = new ArrayList<>(rows);
    copy.sort(Comparator.comparing(Object::toString));
    return copy;
  }

  @Test
  void inMemoryChainReturnsTheConnectionRows() {
    List<List<Object>> nativeRows = new ArrayList<>();
    try (Database database =
            Database.open(PipelineFixture.fixture("csr-scan/csr-deletes-db/csr-deletes-db"));
        Connection connection = database.connect();
        QueryResults.Rows result = QueryResults.materialize(connection.query(QUERY))) {
      for (Object[] row : result.rows()) {
        nativeRows.add(Arrays.asList(row));
      }
    }
    InMemoryStorage storage = CsrDeletesInMemory.storage();
    List<List<Object>> memoryRows =
        InMemoryQueries.execute(storage, InMemoryStatistics.of(storage), QUERY);
    assertFalse(nativeRows.isEmpty());
    assertEquals(sorted(nativeRows), sorted(memoryRows));
    assertEquals(
        sorted(
            List.of(
                List.of(0L, 4L, 4L),
                List.of(0L, 5L, 5L),
                List.of(0L, 6L, 6L),
                List.of(0L, 7L, 7L),
                List.of(1L, 104L, 4L),
                List.of(3L, 304L, 4L),
                List.of(4L, 405L, 5L),
                List.of(6L, 607L, 7L),
                List.of(6L, 608L, 8L))),
        sorted(memoryRows));
  }
}
