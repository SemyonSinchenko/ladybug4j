package io.github.semyonsinchenko.ladybug4j.webhdfs;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.api.Connection;
import io.github.semyonsinchenko.ladybug4j.api.Database;
import io.github.semyonsinchenko.ladybug4j.api.DatabaseOptions;
import io.github.semyonsinchenko.ladybug4j.api.QueryResult;
import io.github.semyonsinchenko.ladybug4j.arrow.ArrowResults;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.apache.arrow.memory.BufferAllocator;
import org.apache.arrow.memory.RootAllocator;
import org.apache.arrow.vector.BigIntVector;
import org.apache.arrow.vector.VectorSchemaRoot;
import org.apache.arrow.vector.ipc.ArrowReader;
import org.junit.jupiter.api.Test;

/**
 * A native database read through WebHDFS (an Ozone-style {@code /volume/bucket/key} path, as its
 * HttpFS gateway serves it) answers like the local file.
 */
class WebHdfsDatabaseTest {

  private static final Path FIXTURE =
      Path.of("..", "fixtures", "native-v49", "optimizer", "benchmark-small-db");

  private static final List<String> QUERIES =
      List.of(
          "MATCH (p:Person) RETURN count(*)",
          "MATCH (a)-[e]->(b) RETURN count(*)",
          "MATCH (p:Person) RETURN p.ID ORDER BY p.ID LIMIT 5");

  private static List<Long> rows(Database database) throws Exception {
    List<Long> rows = new ArrayList<>();
    try (Connection connection = database.connect();
        BufferAllocator allocator = new RootAllocator()) {
      for (String query : QUERIES) {
        try (QueryResult result = connection.query(query);
            ArrowReader reader = ArrowResults.reader(result, allocator)) {
          VectorSchemaRoot root = reader.getVectorSchemaRoot();
          while (reader.loadNextBatch()) {
            BigIntVector values = (BigIntVector) root.getVector(0);
            for (int i = 0; i < root.getRowCount(); i++) {
              rows.add(values.get(i));
            }
          }
        }
      }
    }
    return rows;
  }

  @Test
  void aNativeDatabaseOverWebHdfsAnswersLikeTheLocalFile() throws Exception {
    DatabaseOptions local = DatabaseOptions.defaults().withMemoryBudgetBytes(1L << 30);
    List<Long> expected;
    try (Database database = Database.open(FIXTURE, local)) {
      expected = rows(database);
    }
    try (FakeWebHdfsServer server = new FakeWebHdfsServer()) {
      server.put("/graphs/bench/benchmark-small", Files.readAllBytes(FIXTURE));
      DatabaseOptions options =
          local.withByteSource(WebHdfsByteSources.webhdfs(WebHdfsConfig.simple("ladybug")));
      String location = "webhdfs://" + server.authority() + "/graphs/bench/benchmark-small";
      try (Database database = Database.open(location, options)) {
        assertEquals(expected, rows(database));
      }
      assertEquals(7, expected.size());
      assertTrue(server.opens.get() > 0);
    }
  }
}
