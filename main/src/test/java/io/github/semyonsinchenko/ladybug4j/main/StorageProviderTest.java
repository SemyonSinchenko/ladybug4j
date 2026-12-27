package io.github.semyonsinchenko.ladybug4j.main;

import static io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog.property;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryPurpose;
import io.github.semyonsinchenko.ladybug4j.processor.result.ResultBatch;
import io.github.semyonsinchenko.ladybug4j.storage.InMemoryTables;
import io.github.semyonsinchenko.ladybug4j.storage.spi.StorageContext;
import io.github.semyonsinchenko.ladybug4j.storage.spi.StorageHandle;
import io.github.semyonsinchenko.ladybug4j.storage.spi.StorageProvider;
import io.github.semyonsinchenko.ladybug4j.testplugins.InMemoryStorageProvider;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The storage-provider requirements: a database opens through the selected provider, queries a
 * non-native provider's tables exactly as native ones, uses the provider's statistics or none, and
 * closes the provider's storage once.
 */
class StorageProviderTest {

  private static final int PEOPLE = 200;

  @TempDir Path directory;

  /** Person {@code i} (id {@code i}, group {@code i % 4}) knows {@code i + 1} and {@code i + 3}. */
  private static InMemoryTables tables() {
    TestCatalog catalog =
        new TestCatalog()
            .node(
                "Person",
                "id",
                property("id", LogicalTypeId.INT64),
                property("g", LogicalTypeId.INT64))
            .rel("knows", "Person", "Person");
    Object[] ids = new Object[PEOPLE];
    Object[] groups = new Object[PEOPLE];
    for (int i = 0; i < PEOPLE; i++) {
      ids[i] = (long) i;
      groups[i] = (long) (i % 4);
    }
    InMemoryTables.Builder builder =
        InMemoryTables.builder(catalog).column("Person", "id", ids).column("Person", "g", groups);
    for (int i = 0; i < PEOPLE; i++) {
      builder.edge("knows", i, (i + 1) % PEOPLE);
      builder.edge("knows", i, (i + 3) % PEOPLE);
    }
    return builder.build();
  }

  private static DatabaseOptions options(StorageProvider provider) {
    return TestDatabases.options(2, 1L << 30, Duration.ofSeconds(5))
        .withStorageProviders(StorageProviders.builtIn().with(provider).select(provider.name()));
  }

  private static List<String> rows(Connection connection, String query) {
    List<String> rows = new ArrayList<>();
    try (QueryResult result = connection.query(query)) {
      for (ResultBatch next = result.next(); next != null; next = result.next()) {
        try (ResultBatch batch = next) {
          for (int row = 0; row < batch.rowCount(); row++) {
            StringBuilder line = new StringBuilder();
            for (int column = 0; column < batch.columnCount(); column++) {
              line.append(column == 0 ? "" : "|").append(batch.getLong(row, column));
            }
            rows.add(line.toString());
          }
        }
      }
    }
    rows.sort(null);
    return rows;
  }

  @Test
  void aDatabaseQueriesAPluginProvidersTables() {
    for (boolean statistics : new boolean[] {true, false}) {
      InMemoryStorageProvider provider =
          new InMemoryStorageProvider("memory", tables(), statistics);
      try (Database database = Database.open(directory.resolve("none"), options(provider));
          Connection connection = database.connect()) {
        assertEquals(List.of("200"), rows(connection, "MATCH (p:Person) RETURN count(*)"));
        assertEquals(
            List.of("400"),
            rows(connection, "MATCH (a:Person)-[:knows]->(b:Person) RETURN count(*)"));
        // Groups of the people person 0 knows: 1 % 4 and 3 % 4.
        assertEquals(
            List.of("1", "3"),
            rows(connection, "MATCH (a:Person {id: 0})-[:knows]->(b:Person) RETURN b.g"));
        // Two hops from person 5: 7, 9, 9 and 11, so person 9 twice.
        assertEquals(
            List.of("11", "7", "9", "9"),
            rows(
                connection,
                "MATCH (a:Person {id: 5})-[:knows]->(:Person)-[:knows]->(c:Person) RETURN c.id"));
        assertEquals(List.of(), database.indexDescriptors(0));
        assertThrows(IllegalStateException.class, database::pageCacheStatus);
        assertEquals(0, provider.openReads(), "every read was released");
      }
      assertEquals(1, provider.opened());
      assertEquals(1, provider.closed(), "the database closed the provider's storage once");
    }
  }

  @Test
  void theNativeProviderIsTheBuiltInDefault() {
    StorageProviders builtIn = StorageProviders.builtIn();
    assertEquals(List.of("native"), builtIn.names());
    assertEquals("native", builtIn.selected().name());
    assertEquals(builtIn.names(), DatabaseOptions.defaults().storageProviders().names());
    StorageProviders more = builtIn.with(new InMemoryStorageProvider("memory", tables(), false));
    assertEquals(List.of("native", "memory"), more.names());
    assertEquals("native", more.selected().name(), "adding a provider keeps the selection");
    assertThrows(IllegalArgumentException.class, () -> more.select("nope"));
    assertThrows(
        IllegalArgumentException.class,
        () -> more.with(new InMemoryStorageProvider("native", tables(), false)));
  }

  @Test
  void aProviderThatFailsToOpenLeavesNothingOpen() {
    StorageProvider failing =
        new StorageProvider() {
          @Override
          public String name() {
            return "failing";
          }

          @Override
          public StorageHandle open(String location, StorageContext context) {
            context.derivedMemory("failing provider state").allocate(4096, MemoryPurpose.SCRATCH);
            throw new IllegalStateException("no storage here");
          }
        };
    IllegalStateException failure =
        assertThrows(
            IllegalStateException.class,
            () -> Database.open(directory.resolve("none"), options(failing)));
    assertEquals("no storage here", failure.getMessage());
    assertTrue(failure.getSuppressed().length == 0, "no leak was reported");
  }
}
