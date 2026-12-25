package io.github.semyonsinchenko.ladybug4j.main;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryManager;
import io.github.semyonsinchenko.ladybug4j.main.testing.NativeFixtures;
import io.github.semyonsinchenko.ladybug4j.processor.result.ResultBatch;
import io.github.semyonsinchenko.ladybug4j.storage.CheckpointFingerprint.DatabaseChangedException;
import io.github.semyonsinchenko.ladybug4j.storage.PendingWalArtifacts.PendingArtifactException;
import io.github.semyonsinchenko.ladybug4j.testplugins.MemoryByteSources;
import java.nio.file.Files;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * The byte-source requirements: the native provider reads a database through the byte source of its
 * location's scheme with the same results as from a local file, refuses pending artifacts and a
 * replaced object through it, and closes what it opened.
 */
class ByteSourceTest {

  private static final String LOCATION = "mem://bucket/benchmark-small";

  private static final List<String> QUERIES =
      List.of(
          "MATCH (p:Person) RETURN count(*)",
          "MATCH (a)-[e]->(b) RETURN count(*)",
          "MATCH (p:Person) RETURN p.ID ORDER BY p.ID LIMIT 5");

  private static MemoryByteSources fixtureInMemory() throws Exception {
    return new MemoryByteSources()
        .put(LOCATION, Files.readAllBytes(NativeFixtures.benchmarkDatabase()));
  }

  private static DatabaseOptions options(MemoryByteSources bytes) {
    return TestDatabases.options(2, 1L << 30, Duration.ofSeconds(5))
        .withByteSources(ByteSources.builtIn().with(bytes));
  }

  private static List<String> rows(Database database) {
    List<String> rows = new ArrayList<>();
    try (Connection connection = database.connect()) {
      for (String query : QUERIES) {
        try (QueryResult result = connection.query(query)) {
          for (ResultBatch next = result.next(); next != null; next = result.next()) {
            try (ResultBatch batch = next) {
              for (int row = 0; row < batch.rowCount(); row++) {
                rows.add(query + " -> " + batch.getLong(row, 0));
              }
            }
          }
        }
      }
    }
    return rows;
  }

  @Test
  void aNativeDatabaseReadsThroughAPluginByteSourceAsFromALocalFile() throws Exception {
    MemoryByteSources bytes = fixtureInMemory();
    List<String> local;
    try (Database database = Database.open(NativeFixtures.benchmarkDatabase(), options(bytes))) {
      local = rows(database);
    }
    assertEquals(0, bytes.opened(), "a plain path reads local files");
    try (Database database = Database.open(LOCATION, options(bytes))) {
      assertEquals(local, rows(database));
    }
    assertEquals(7, local.size());
    assertEquals(1, bytes.opened());
    assertEquals(1, bytes.closed(), "the database closed the source it opened");
    assertTrue(bytes.reads() > 0);
  }

  @Test
  void aPendingArtifactBesideAPluginLocationRefusesTheOpen() throws Exception {
    MemoryByteSources bytes = fixtureInMemory().put(LOCATION + ".wal", new byte[0]);
    PendingArtifactException refused =
        assertThrows(PendingArtifactException.class, () -> Database.open(LOCATION, options(bytes)));
    assertTrue(refused.getMessage().contains(LOCATION + ".wal"), refused.getMessage());
    assertEquals(0, bytes.opened(), "the source is never opened");
  }

  @Test
  void anObjectReplacedWhileOpeningFailsTheOpenAndLeavesNothingOpen() throws Exception {
    MemoryByteSources bytes = fixtureInMemory();
    DatabaseOptions options = options(bytes);
    MemoryManager memory =
        new MemoryManager(
            options.memoryBudgetBytes(),
            options.queryMemoryLimitBytes(),
            options.memoryWaitTimeout());
    DatabaseChangedException changed =
        assertThrows(
            DatabaseChangedException.class,
            () -> Database.open(LOCATION, options, memory, () -> bytes.touch(LOCATION)));
    assertEquals(LOCATION, changed.location());
    assertTrue(
        changed.components().contains(DatabaseChangedException.Component.IDENTITY),
        changed.getMessage());
    assertEquals(0, changed.getSuppressed().length, "no leak was reported");
    assertEquals(1, bytes.closed());
  }

  @Test
  void locationsResolveToTheByteSourceOfTheirScheme() throws Exception {
    MemoryByteSources bytes = fixtureInMemory();
    ByteSources sources = ByteSources.builtIn().with(bytes);
    assertEquals(List.of("file"), ByteSources.builtIn().schemes());
    assertEquals(List.of("file", "mem"), sources.schemes());
    assertEquals("file", ByteSources.schemeOf("relative/db"));
    assertEquals("file", ByteSources.schemeOf("/data/my://db"));
    assertEquals("mem", ByteSources.schemeOf(LOCATION));
    assertEquals(bytes, sources.forLocation("MEM://bucket/db"));
    assertEquals("file", sources.forLocation("file:///data/db").scheme());
    assertThrows(IllegalArgumentException.class, () -> sources.forLocation("s3://bucket/db"));
    assertThrows(IllegalArgumentException.class, () -> sources.with(new MemoryByteSources()));
    assertThrows(
        IllegalArgumentException.class,
        () -> Database.open("s3://bucket/db", options(bytes)),
        "an unknown scheme fails before anything opens");
  }
}
