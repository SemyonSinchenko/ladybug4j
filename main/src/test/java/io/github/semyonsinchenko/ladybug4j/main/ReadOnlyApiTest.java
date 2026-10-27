package io.github.semyonsinchenko.ladybug4j.main;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.support.UnsupportedFeatureException;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.main.binder.BinderFixtures;
import io.github.semyonsinchenko.ladybug4j.processor.ExecutionOptions;
import io.github.semyonsinchenko.ladybug4j.processor.QueryExecutionException;
import io.github.semyonsinchenko.ladybug4j.storage.PendingWalArtifacts;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Arrays;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * The read-only main API over native fixture databases (task 6.1): typed rows from a filter query,
 * the stable hash-join diagnostic at prepare, interrupt, repeated execution of one prepared
 * statement, pending-WAL refusal at open, and a bounded worker join at close.
 */
class ReadOnlyApiTest {

  static Path benchmarkDatabase() {
    return BinderFixtures.repositoryRoot()
        .resolve("fixtures/native-v47/optimizer/benchmark-small-db");
  }

  static Path bulkDatabase() {
    return BinderFixtures.repositoryRoot()
        .resolve("fixtures/native-v47/csr-scan/csr-scan-db/csr-scan-db");
  }

  @Test
  void aFilterQueryReturnsTypedRows() {
    try (Database database = Database.open(benchmarkDatabase());
        Connection connection = database.connect();
        QueryResult result =
            connection.query(
                "MATCH (p:Person) WHERE p.firstName = 'First001' RETURN p.ID, p.lastName")) {
      assertEquals(2, result.columnCount());
      assertEquals("p.ID", result.columnName(0));
      assertEquals(LogicalTypeId.INT64, result.columnType(0));
      assertEquals(LogicalTypeId.STRING, result.columnType(1));
      assertEquals(11, result.rowCount());
      long[] ids = new long[11];
      for (int row = 0; row < 11; row++) {
        ids[row] = result.getLong(row, 0);
        assertTrue(result.getString(row, 1).startsWith("Last"));
      }
      Arrays.sort(ids);
      assertEquals(1000042, ids[0]);
      assertTrue(result.renderProfile().contains("SCAN_NODE_TABLE"));
    }
  }

  @Test
  void aPreparedStatementExecutesRepeatedlyWithEqualResults() {
    try (Database database = Database.open(benchmarkDatabase(), options(4));
        Connection connection = database.connect()) {
      PreparedStatement statement =
          connection.prepare(
              "MATCH (a:Person)-[s:studyAt]->(o:Organisation) RETURN a.ID, s.classYear");
      long first;
      try (QueryResult result = connection.execute(statement)) {
        first = checksum(result);
      }
      try (QueryResult result = connection.execute(statement)) {
        assertEquals(first, checksum(result));
      }
      assertTrue(statement.explain().contains("SCAN_REL_TABLE"));
    }
  }

  private static long checksum(QueryResult result) {
    long sum = 0;
    for (long row = 0; row < result.rowCount(); row++) {
      sum += result.getLong(row, 0) * 31 + result.getLong(row, 1);
    }
    return sum * 1_000_003 + result.rowCount();
  }

  @Test
  void aHashJoinQueryFailsAtPrepareWithTheStageTwentyDiagnostic() throws IOException {
    String query =
        Files.readString(
            BinderFixtures.repositoryRoot()
                .resolve("benchmark/harness/workload/queries/q01.cypher"));
    try (Database database = Database.open(benchmarkDatabase());
        Connection connection = database.connect()) {
      UnsupportedFeatureException failure =
          assertThrows(UnsupportedFeatureException.class, () -> connection.prepare(query));
      assertEquals("LBJ-processor-hash-join", failure.diagnosticId());
    }
  }

  @Test
  @Timeout(60)
  void interruptCancelsARunningExecution() throws Exception {
    try (Database database = Database.open(bulkDatabase(), options(2));
        Connection connection = database.connect()) {
      PreparedStatement statement = connection.prepare("MATCH (b:bulk) RETURN b.id");
      AtomicBoolean done = new AtomicBoolean();
      CompletableFuture<QueryExecutionException> cancelled =
          CompletableFuture.supplyAsync(
              () -> {
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(40);
                try {
                  while (System.nanoTime() < deadline) {
                    try (QueryResult ignored = connection.execute(statement)) {
                      // Completed before the interrupt landed; try again.
                    } catch (QueryExecutionException failure) {
                      return failure;
                    }
                  }
                  return null;
                } finally {
                  done.set(true);
                }
              });
      while (!done.get()) {
        connection.interrupt();
        Thread.onSpinWait();
      }
      QueryExecutionException failure = cancelled.get(50, TimeUnit.SECONDS);
      assertEquals(QueryExecutionException.CANCELLED, failure.diagnosticId());
      try (QueryResult result = connection.execute(statement)) {
        assertEquals(131_080, result.rowCount(), "the connection stays usable after a cancel");
      }
    }
  }

  @Test
  void aPendingWalIsRefusedAtOpenWithNoFileModified(@TempDir Path directory) throws IOException {
    Path copy = directory.resolve("benchmark-small-db");
    Files.copy(benchmarkDatabase(), copy);
    Path wal = copy.resolveSibling("benchmark-small-db.wal");
    Files.write(wal, new byte[] {7});
    byte[] before = Files.readAllBytes(copy);
    assertThrows(PendingWalArtifacts.PendingArtifactException.class, () -> Database.open(copy));
    assertTrue(Arrays.equals(before, Files.readAllBytes(copy)));
    assertTrue(Arrays.equals(new byte[] {7}, Files.readAllBytes(wal)));
  }

  @Test
  void closeJoinsTheWorkersWithinTheJoinTimeout() {
    Database database = Database.open(benchmarkDatabase(), options(3));
    try (Connection connection = database.connect();
        QueryResult result = connection.query("MATCH (t:Tag) RETURN t.name")) {
      assertEquals(120, result.rowCount());
    }
    long start = System.nanoTime();
    database.close();
    assertTrue(System.nanoTime() - start < Duration.ofSeconds(30).toNanos());
    database.close();
    assertThrows(IllegalStateException.class, database::connect);
  }

  private static DatabaseOptions options(int threads) {
    return new DatabaseOptions(
        new ExecutionOptions(threads, Duration.ofMinutes(2), Duration.ofSeconds(30)),
        DatabaseOptions.DEFAULT_QUERY_MEMORY_LIMIT);
  }
}
