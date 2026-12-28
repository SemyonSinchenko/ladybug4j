package io.github.semyonsinchenko.ladybug4j.api;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.main.testing.NativeFixtures;
import io.github.semyonsinchenko.ladybug4j.optimizer.spi.OptimizerRule;
import io.github.semyonsinchenko.ladybug4j.optimizer.spi.RuleContext;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator;
import io.github.semyonsinchenko.ladybug4j.processor.TextResultFormat;
import io.github.semyonsinchenko.ladybug4j.processor.spi.ResultUnit;
import io.github.semyonsinchenko.ladybug4j.storage.InMemoryTables;
import io.github.semyonsinchenko.ladybug4j.testplugins.InMemoryStorageProvider;
import io.github.semyonsinchenko.ladybug4j.testplugins.MathFunctions;
import io.github.semyonsinchenko.ladybug4j.testplugins.MemoryByteSources;
import io.github.semyonsinchenko.ladybug4j.testplugins.Series;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.apache.arrow.memory.BufferAllocator;
import org.apache.arrow.memory.RootAllocator;
import org.apache.arrow.vector.BigIntVector;
import org.apache.arrow.vector.LargeVarCharVector;
import org.apache.arrow.vector.VectorSchemaRoot;
import org.apache.arrow.vector.ipc.ArrowReader;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.api.io.TempDir;

/** The public Java API over the {@code benchmark-small} fixture. */
class DatabaseApiTest {

  private static final String QUERY =
      "MATCH (p:Person) WHERE p.firstName = $name RETURN p.ID, p.lastName ORDER BY p.ID";

  private static DatabaseOptions small() {
    return DatabaseOptions.defaults().withMemoryBudgetBytes(1L << 30).withThreads(2);
  }

  @Test
  void aQueryReadsItsRowsThroughAnArrowReader() throws Exception {
    try (BufferAllocator allocator = new RootAllocator();
        Database database = Database.open(NativeFixtures.benchmarkDatabase(), small());
        Connection connection = database.connect()) {
      PreparedStatement statement =
          connection.prepare(QUERY, QueryParameters.empty().withString("name", "First001"));
      List<String> rows = new ArrayList<>();
      try (QueryResult result = connection.execute(statement)) {
        assertEquals(2, result.columnCount());
        assertEquals("p.ID", result.columnName(0));
        assertEquals("INT64", result.columnType(0));
        assertEquals("STRING", result.columnType(1));
        try (ArrowReader reader = ArrowStreamReaders.reader(result, allocator)) {
          VectorSchemaRoot root = reader.getVectorSchemaRoot();
          while (reader.loadNextBatch()) {
            BigIntVector ids = (BigIntVector) root.getVector(0);
            LargeVarCharVector names = (LargeVarCharVector) root.getVector(1);
            for (int i = 0; i < root.getRowCount(); i++) {
              rows.add(ids.get(i) + " " + new String(names.get(i), StandardCharsets.UTF_8));
            }
          }
        }
        fails(ClientErrorCodes.INVALID_STATE, () -> ArrowStreamReaders.reader(result, allocator));
      }
      assertEquals(11, rows.size());
      assertEquals("1000042 Last237", rows.get(0));
      // Execution values override the prepared defaults for one run.
      try (QueryResult result =
              connection.execute(
                  statement, QueryParameters.empty().withString("name", "no such name"));
          ArrowReader reader = ArrowStreamReaders.reader(result, allocator)) {
        int count = 0;
        while (reader.loadNextBatch()) {
          count += reader.getVectorSchemaRoot().getRowCount();
        }
        assertEquals(0, count);
      }
    }
  }

  @Test
  void databasesSharingABudgetTogetherStayWithinIt() throws Exception {
    SharedMemoryBudget shared = SharedMemoryBudget.of(256L << 20);
    assertEquals(256L << 20, shared.budgetBytes());
    DatabaseOptions options = small().withSharedMemoryBudget(shared);
    try (BufferAllocator allocator = new RootAllocator();
        Database first = Database.open(NativeFixtures.benchmarkDatabase(), options);
        Database second = Database.open(NativeFixtures.benchmarkDatabase(), options)) {
      assertEquals(2, shared.databaseCount());
      for (Database database : List.of(first, second)) {
        try (Connection connection = database.connect();
            QueryResult result = connection.query("MATCH (p:Person) RETURN p.ID, p.lastName");
            ArrowReader reader = ArrowStreamReaders.reader(result, allocator)) {
          long rows = 0;
          while (reader.loadNextBatch()) {
            rows += reader.getVectorSchemaRoot().getRowCount();
            assertTrue(shared.usedBytes() <= shared.budgetBytes());
          }
          assertTrue(rows > 0);
        }
      }
      second.close();
      assertEquals(1, shared.databaseCount());
    }
    assertEquals(0, shared.databaseCount());
    assertEquals(0, shared.usedBytes(), "closed databases return every byte");
    fails(ClientErrorCodes.INVALID_ARGUMENT, () -> SharedMemoryBudget.of(1 << 20));
    fails(ClientErrorCodes.INVALID_ARGUMENT, () -> small().withSharedMemoryBudget(null));
  }

  @Test
  void aClosedResultCannotBeRead() {
    try (BufferAllocator allocator = new RootAllocator();
        Database database = Database.open(NativeFixtures.benchmarkDatabase(), small());
        Connection connection = database.connect()) {
      QueryResult result = connection.query("MATCH (p:Person) RETURN p.ID");
      result.close();
      fails(ClientErrorCodes.INVALID_STATE, () -> ArrowStreamReaders.reader(result, allocator));
    }
  }

  @Test
  void failuresCarryStableCodesAndPositions() {
    try (Database database = Database.open(NativeFixtures.benchmarkDatabase(), small());
        Connection connection = database.connect()) {
      ClientException parser =
          assertThrows(ClientException.class, () -> connection.prepare("MATCH (p:Person RETURN p"));
      assertEquals(ClientErrorCodes.PARSER, parser.code());
      assertEquals(
          ClientErrorCodes.BINDER, code(() -> connection.prepare("MATCH (x:Nope) RETURN x")));
      fails(ClientErrorCodes.INVALID_ARGUMENT, () -> connection.setTimeZone("Nowhere/Never"));
      fails(
          ClientErrorCodes.INVALID_ARGUMENT, () -> QueryParameters.empty().withInt8("tiny", 1_000));
    }
    fails(ClientErrorCodes.OPEN, () -> Database.open(Path.of("no-such-database"), small()));
  }

  @Test
  void optionsAreCheckedKeysAndValues() {
    DatabaseOptions options =
        DatabaseOptions.defaults().with("threads", "3").with("codegen", "INTERPRETED");
    assertEquals(Map.of("threads", "3", "codegen", "INTERPRETED"), options.settings());
    fails(ClientErrorCodes.INVALID_ARGUMENT, () -> options.with("no_such_option", "1"));
    fails(ClientErrorCodes.INVALID_ARGUMENT, () -> options.with("threads", "many"));
    fails(ClientErrorCodes.INVALID_ARGUMENT, () -> options.with("exclusive_reads", "yes"));
    fails(
        ClientErrorCodes.INVALID_ARGUMENT,
        () ->
            Database.open(
                NativeFixtures.benchmarkDatabase(), options.with("max_running_queries", "-1")));
    fails(
        ClientErrorCodes.INVALID_ARGUMENT,
        () ->
            Database.open(
                NativeFixtures.benchmarkDatabase(), options.with("plan_cache_entries", "-1")));
    try (Database uncached =
            Database.open(
                NativeFixtures.benchmarkDatabase(), options.with("plan_cache_entries", "0"));
        Connection connection = uncached.connect();
        QueryResult result = connection.query("MATCH (p:Person) RETURN count(*)")) {
      assertEquals(1, result.columnCount());
    }
    try (Database limited =
            Database.open(
                NativeFixtures.benchmarkDatabase(), options.with("max_running_queries", "2"));
        Connection connection = limited.connect();
        QueryResult result = connection.query("MATCH (p:Person) RETURN count(*)")) {
      assertEquals(1, result.columnCount());
    }
    fails(
        ClientErrorCodes.INVALID_ARGUMENT,
        () ->
            Database.open(NativeFixtures.benchmarkDatabase(), options.with("codegen", "FASTEST")));
    fails(
        ClientErrorCodes.INVALID_ARGUMENT,
        () ->
            Database.open(
                NativeFixtures.benchmarkDatabase(), options.with("optimizer_rules", "NoSuchRule")));
    try (Database database =
        Database.open(NativeFixtures.benchmarkDatabase(), small().with("codegen", "INTERPRETED"))) {
      try (Connection connection = database.connect();
          QueryResult result = connection.query("MATCH (p:Person) RETURN count(*)")) {
        assertEquals(1, result.columnCount());
      }
    }
  }

  /** A plugin rule that records one reason and keeps the plan, or refuses every plan. */
  private record PluginRule(String name, boolean refuse) implements OptimizerRule {

    @Override
    public Optional<Placement> placement() {
      return Optional.of(Placement.after("FilterPushDownOptimizer"));
    }

    @Override
    public LogicalOperator apply(LogicalOperator root, RuleContext context) {
      if (refuse) {
        throw new IllegalStateException(name + " refuses every plan");
      }
      context.reason(name + " saw " + context.statisticsState());
      return root;
    }
  }

  @Test
  void aPluginRuleRunsThroughThePublicOptions() {
    try (Database database =
            Database.open(
                NativeFixtures.benchmarkDatabase(),
                small().withOptimizerRule(new PluginRule("KeepsPlans", false)));
        Connection connection = database.connect();
        QueryResult result = connection.query("MATCH (p:Person) RETURN count(*)")) {
      assertEquals(1, result.columnCount());
    }
    try (Database database =
            Database.open(
                NativeFixtures.benchmarkDatabase(),
                small().withOptimizerRule(new PluginRule("RefusesPlans", true)));
        Connection connection = database.connect()) {
      ClientException failure =
          assertThrows(
              ClientException.class, () -> connection.query("MATCH (p:Person) RETURN count(*)"));
      assertTrue(failure.getMessage().contains("optimizer rule RefusesPlans (user rule) failed"));
    }
    // A rule whose name clashes with a pass of the optimizer opens nothing.
    fails(
        ClientErrorCodes.INVALID_ARGUMENT,
        () ->
            Database.open(
                NativeFixtures.benchmarkDatabase(),
                small().withOptimizerRule(new PluginRule("FilterPushDownOptimizer", false))));
  }

  @Test
  void discoveryIsOffByDefaultAndLoadsDeclaredProvidersWhenOn() {
    try (Database database = Database.open(NativeFixtures.benchmarkDatabase(), small());
        Connection connection = database.connect();
        QueryResult result = connection.query("MATCH (p:Person) RETURN count(*)")) {
      assertEquals(1, result.columnCount());
    }
    try (Database database =
            Database.open(
                NativeFixtures.benchmarkDatabase(), small().with("discover_plugins", "true"));
        Connection connection = database.connect()) {
      ClientException failure =
          assertThrows(
              ClientException.class, () -> connection.query("MATCH (p:Person) RETURN count(*)"));
      assertTrue(failure.getMessage().contains("DiscoveredTestRule"));
    }
  }

  @Test
  void aPluginFormatReturnsTheRowsOfTheArrowResult() throws Exception {
    String query = "MATCH (a:Person)-[:knows]->(b:Person) RETURN a.ID, b.ID";
    List<String> arrowRows = new ArrayList<>();
    List<String> textRows = new ArrayList<>();
    try (BufferAllocator allocator = new RootAllocator();
        Database database =
            Database.open(
                NativeFixtures.benchmarkDatabase(),
                small().withResultFormat(new TextResultFormat("text", 100)));
        Connection connection = database.connect()) {
      assertEquals("arrow", connection.resultFormat());
      try (QueryResult result = connection.query(query);
          ArrowReader reader = ArrowStreamReaders.reader(result, allocator)) {
        VectorSchemaRoot root = reader.getVectorSchemaRoot();
        while (reader.loadNextBatch()) {
          BigIntVector a = (BigIntVector) root.getVector(0);
          BigIntVector b = (BigIntVector) root.getVector(1);
          for (int i = 0; i < root.getRowCount(); i++) {
            arrowRows.add(a.get(i) + "|" + b.get(i));
          }
        }
      }
      connection.setResultFormat("text");
      assertEquals("text", connection.resultFormat());
      try (QueryResult result = connection.query(query)) {
        for (ResultUnit unit = result.nextUnit(); unit != null; unit = result.nextUnit()) {
          textRows.addAll(((TextResultFormat.TextUnit) unit).lines());
          unit.close();
        }
        fails(ClientErrorCodes.INVALID_STATE, () -> ArrowStreamReaders.reader(result, allocator));
      }
      try (QueryResult result = connection.query(query)) {
        fails(ClientErrorCodes.INVALID_STATE, () -> ArrowStreamReaders.reader(result, allocator));
      }
    }
    assertTrue(arrowRows.size() > 100, "rows " + arrowRows.size());
    Collections.sort(arrowRows);
    Collections.sort(textRows);
    assertEquals(arrowRows, textRows);
  }

  @Test
  void aFormatRejectsAColumnItCannotWriteBeforeTheQueryRuns() {
    String doubles = "MATCH (a:Person) RETURN a.ID, 1.5 AS ratio";
    try (Database database =
            Database.open(
                NativeFixtures.benchmarkDatabase(),
                small().withResultFormat(new TextResultFormat("text", 100)));
        Connection connection = database.connect()) {
      PreparedStatement underArrow = connection.prepare(doubles);
      PreparedStatement ids = connection.prepare("MATCH (a:Person) RETURN a.ID");
      connection.setResultFormat("text");
      String code = TextResultFormat.UNSUPPORTED_COLUMN.diagnosticId();
      assertEquals(code, code(() -> connection.prepare(doubles)));
      // Prepared under Arrow, executed under the text format: checked again before it runs.
      assertEquals(code, code(() -> connection.execute(underArrow)));
      try (QueryResult result = connection.execute(ids)) {
        ResultUnit unit = result.nextUnit();
        assertTrue(unit != null && unit.rowCount() > 0);
        unit.close();
      }
      connection.setResultFormat("arrow");
      try (QueryResult result = connection.execute(underArrow)) {
        assertEquals("DOUBLE", result.columnType(1));
      }
    }
  }

  @Test
  void aStartedResultReportsItsEndOnlyWhenKnown() {
    try (Database database =
            Database.open(
                NativeFixtures.benchmarkDatabase(),
                small().withResultFormat(new TextResultFormat("text", 100)));
        Connection connection = database.connect()) {
      connection.setResultFormat("text");
      PreparedStatement statement = connection.prepare("MATCH (p:Person) RETURN p.ID");
      try (QueryResult result = connection.start(statement, QueryParameters.empty())) {
        assertFalse(result.isExhausted());
        long rows = 0;
        for (ResultUnit unit = result.nextUnit(); unit != null; unit = result.nextUnit()) {
          assertFalse(result.isExhausted() && rows == 0);
          rows += unit.rowCount();
          unit.close();
        }
        assertEquals(250, rows);
        assertTrue(result.isExhausted());
      }
      Database.AdmissionStatus admission = database.admissionStatus();
      assertEquals(0, admission.limit());
      assertEquals(0, admission.running());
      assertTrue(admission.admitted() >= 1);
      try (QueryResult ignored = connection.query("MATCH (p:Person) RETURN p.ID")) {
        assertTrue(database.admissionStatus().admitted() > admission.admitted());
      }
    }
  }

  @Test
  void clientErrorsCarryTheirCauseCode() {
    try (Database database = Database.open(NativeFixtures.benchmarkDatabase(), small());
        Connection connection = database.connect()) {
      ClientException division =
          assertThrows(
              ClientException.class,
              () -> {
                try (QueryResult result = connection.query("MATCH (p:Person) RETURN p.ID / 0")) {
                  while (result.nextUnit() != null) {}
                }
              });
      assertTrue(division.causeCode().startsWith("LBJ-client-value-"), division.causeCode());
      ClientException write =
          assertThrows(ClientException.class, () -> connection.query("CREATE (:Tag {ID: 1})"));
      assertEquals(ClientErrorCodes.UNSUPPORTED, write.causeCode());
      ClientException syntax =
          assertThrows(ClientException.class, () -> connection.query("MATCH (p RETURN p"));
      assertEquals(syntax.code(), syntax.causeCode());
    }
  }

  @Test
  void unknownAndDuplicateFormatsFail() {
    try (Database database = Database.open(NativeFixtures.benchmarkDatabase(), small());
        Connection connection = database.connect()) {
      fails(ClientErrorCodes.INVALID_ARGUMENT, () -> connection.setResultFormat("nope"));
      assertEquals("arrow", connection.resultFormat());
    }
    fails(
        ClientErrorCodes.INVALID_ARGUMENT,
        () ->
            Database.open(
                NativeFixtures.benchmarkDatabase(),
                small()
                    .withResultFormat(new TextResultFormat("text", 10))
                    .withResultFormat(new TextResultFormat("text", 20))));
    fails(
        ClientErrorCodes.INVALID_ARGUMENT,
        () ->
            Database.open(
                NativeFixtures.benchmarkDatabase(),
                small().withResultFormat(new TextResultFormat("arrow", 10))));
  }

  @Test
  void aPluginStorageProviderOpensThroughThePublicOptions(@TempDir Path directory)
      throws Exception {
    TestCatalog catalog =
        new TestCatalog()
            .node("City", "id", TestCatalog.property("id", LogicalTypeId.INT64))
            .rel("road", "City", "City");
    InMemoryTables tables =
        InMemoryTables.builder(catalog)
            .column("City", "id", 10L, 20L, 30L)
            .edge("road", 0, 1)
            .edge("road", 1, 2)
            .build();
    DatabaseOptions options =
        small()
            .withStorageProvider(new InMemoryStorageProvider("memory", tables, false))
            .with("storage_provider", "memory");
    List<Long> rows = new ArrayList<>();
    try (BufferAllocator allocator = new RootAllocator();
        Database database = Database.open(directory, options);
        Connection connection = database.connect();
        QueryResult result =
            connection.query("MATCH (a:City)-[:road]->(b:City) RETURN b.id ORDER BY b.id");
        ArrowReader reader = ArrowStreamReaders.reader(result, allocator)) {
      while (reader.loadNextBatch()) {
        BigIntVector ids = (BigIntVector) reader.getVectorSchemaRoot().getVector(0);
        for (int i = 0; i < reader.getVectorSchemaRoot().getRowCount(); i++) {
          rows.add(ids.get(i));
        }
      }
    }
    assertEquals(List.of(20L, 30L), rows);
    fails(
        ClientErrorCodes.INVALID_ARGUMENT,
        () -> Database.open(directory, small().with("storage_provider", "nope")));
    fails(
        ClientErrorCodes.INVALID_ARGUMENT,
        () ->
            Database.open(
                directory,
                small().withStorageProvider(new InMemoryStorageProvider("native", tables, false))));
  }

  @Test
  void aPluginFunctionLibraryAddsFunctionsThroughThePublicOptions() throws Exception {
    List<Long> rows = new ArrayList<>();
    try (BufferAllocator allocator = new RootAllocator();
        Database database =
            Database.open(
                NativeFixtures.benchmarkDatabase(),
                small().withFunctionLibrary(new MathFunctions("math")));
        Connection connection = database.connect();
        QueryResult result = connection.query("MATCH (p:Person) RETURN cube(count(*))");
        ArrowReader reader = ArrowStreamReaders.reader(result, allocator)) {
      while (reader.loadNextBatch()) {
        rows.add(((BigIntVector) reader.getVectorSchemaRoot().getVector(0)).get(0));
      }
    }
    assertEquals(1, rows.size());
    assertTrue(rows.get(0) > 0);
    // A plugin table function feeds a plugin aggregate: 1 * 2 * 3 * 4.
    try (BufferAllocator allocator = new RootAllocator();
        Database database =
            Database.open(
                NativeFixtures.benchmarkDatabase(),
                small()
                    .withFunctionLibrary(new MathFunctions("math"))
                    .withTableFunction(new Series("series")));
        Connection connection = database.connect();
        QueryResult result = connection.query("CALL series(1, 4) RETURN product(value)");
        ArrowReader reader = ArrowStreamReaders.reader(result, allocator)) {
      assertTrue(reader.loadNextBatch());
      assertEquals(24, ((BigIntVector) reader.getVectorSchemaRoot().getVector(0)).get(0));
    }
    fails(
        ClientErrorCodes.INVALID_ARGUMENT,
        () ->
            Database.open(
                NativeFixtures.benchmarkDatabase(),
                small()
                    .withFunctionLibrary(new MathFunctions("math"))
                    .withFunctionLibrary(new MathFunctions("again"))));
    fails(
        ClientErrorCodes.INVALID_ARGUMENT,
        () ->
            Database.open(
                NativeFixtures.benchmarkDatabase(),
                small().withTableFunction(new Series("show_tables"))));
  }

  @Test
  void aPluginByteSourceServesItsSchemeThroughThePublicOptions() throws Exception {
    MemoryByteSources bytes =
        new MemoryByteSources()
            .put("mem://small", Files.readAllBytes(NativeFixtures.benchmarkDatabase()));
    try (Database database = Database.open("mem://small", small().withByteSource(bytes));
        Connection connection = database.connect();
        QueryResult result = connection.query("MATCH (p:Person) RETURN count(*)");
        BufferAllocator allocator = new RootAllocator();
        ArrowReader reader = ArrowStreamReaders.reader(result, allocator)) {
      long count = 0;
      while (reader.loadNextBatch()) {
        count += ((BigIntVector) reader.getVectorSchemaRoot().getVector(0)).get(0);
      }
      assertTrue(count > 0);
    }
    assertEquals(1, bytes.closed());
    fails(ClientErrorCodes.INVALID_ARGUMENT, () -> Database.open("s3://bucket/db", small()));
    fails(
        ClientErrorCodes.INVALID_ARGUMENT,
        () ->
            Database.open(
                "mem://small",
                small().withByteSource(new MemoryByteSources()).withByteSource(bytes)));
    fails(
        ClientErrorCodes.OPEN, () -> Database.open("mem://absent", small().withByteSource(bytes)));
  }

  private static String code(Executable call) {
    return assertThrows(ClientException.class, call).code();
  }

  private static void fails(String expectedCode, Executable call) {
    assertEquals(expectedCode, code(call));
  }
}
