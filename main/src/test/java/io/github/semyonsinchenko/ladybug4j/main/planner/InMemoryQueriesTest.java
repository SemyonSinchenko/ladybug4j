package io.github.semyonsinchenko.ladybug4j.main.planner;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import io.github.semyonsinchenko.ladybug4j.codegen.CodegenOptions;
import io.github.semyonsinchenko.ladybug4j.main.Connection;
import io.github.semyonsinchenko.ladybug4j.main.Database;
import io.github.semyonsinchenko.ladybug4j.main.DatabaseOptions;
import io.github.semyonsinchenko.ladybug4j.main.PreparedStatement;
import io.github.semyonsinchenko.ladybug4j.main.QueryResults;
import io.github.semyonsinchenko.ladybug4j.main.testing.NativeFixtures;
import io.github.semyonsinchenko.ladybug4j.processor.ExecutionOptions;
import io.github.semyonsinchenko.ladybug4j.processor.QueryProfile;
import io.github.semyonsinchenko.ladybug4j.processor.testing.InMemoryStorage;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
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
            Database.open(NativeFixtures.path("csr-scan/csr-deletes-db/csr-deletes-db"));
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

  /**
   * In every code generation mode the in-memory chain returns the rows and region statuses that
   * {@code Connection} returns over the native fixture in that mode.
   */
  @Test
  void inMemoryChainMatchesTheConnectionInEveryCodegenMode() {
    InMemoryStorage storage = CsrDeletesInMemory.storage();
    for (CodegenOptions.Mode mode : CodegenOptions.Mode.values()) {
      CodegenOptions codegen = CodegenOptions.defaults().withMode(mode);
      List<List<Object>> nativeRows = new ArrayList<>();
      Map<Integer, String> nativeStatus;
      QueryProfile nativeProfile;
      try (Database database =
              Database.open(
                  NativeFixtures.path("csr-scan/csr-deletes-db/csr-deletes-db"),
                  DatabaseOptions.defaults().withCodegen(codegen));
          Connection connection = database.connect()) {
        PreparedStatement statement = connection.prepare(QUERY);
        nativeStatus = statement.codegenStatus();
        try (QueryResults.Rows result = QueryResults.materialize(connection.execute(statement))) {
          for (Object[] row : result.rows()) {
            nativeRows.add(Arrays.asList(row));
          }
          nativeProfile = result.profile();
        }
      }
      InMemoryQueries.Outcome memory =
          InMemoryQueries.execute(
              storage,
              InMemoryStatistics.of(storage),
              QUERY,
              ExecutionOptions.withThreads(1),
              codegen);
      assertEquals(sorted(nativeRows), sorted(memory.rows()), mode.name());
      assertEquals(nativeStatus, memory.codegenStatus(), mode.name());
      for (QueryProfile.Metric metric :
          List.of(QueryProfile.Metric.GENERATED_BATCHES, QueryProfile.Metric.INTERPRETED_BATCHES)) {
        assertEquals(
            nativeProfile.total(metric), memory.profile().total(metric), mode + " " + metric);
      }
    }
  }
}
