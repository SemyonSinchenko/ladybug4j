package io.github.semyonsinchenko.ladybug4j.main;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.contract.Limits;
import io.github.semyonsinchenko.ladybug4j.common.contract.NativeFormat;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryManager;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryPool;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryStatus;
import io.github.semyonsinchenko.ladybug4j.common.memory.ResultStreamRegion;
import io.github.semyonsinchenko.ladybug4j.main.testing.NativeFixtures;
import io.github.semyonsinchenko.ladybug4j.processor.ExecutionOptions;
import io.github.semyonsinchenko.ladybug4j.processor.QueryExecutionException;
import io.github.semyonsinchenko.ladybug4j.processor.result.ResultBatch;
import io.github.semyonsinchenko.ladybug4j.storage.PageCacheStatus;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * The shared page cache seen through the main API: later queries hit pages of earlier ones, workers
 * share frames, execution pressure evicts unpinned frames, a cancelled query keeps no pin, and
 * concurrent queries over the node-scan, CSR-scan, and index fixtures return their sequential
 * results under a small PAGE_CACHE share.
 */
class DatabasePageCacheTest {

  private static final long MIB = 1L << 20;
  // One page-cache block: 64 frames of one page each.
  private static final long PAGE_CACHE_BLOCK_BYTES = 64L * NativeFormat.PAGE_SIZE;
  private static final String BULK_QUERY = "MATCH (b:bulk) RETURN b.id";
  private static final String KNOWS_QUERY =
      "MATCH (a:person)-[k:knows]->(b:person) RETURN a.id, b.id, k.w";

  private static DatabaseOptions options(int threads, long budget) {
    return DatabaseOptions.defaults()
        .withExecution(new ExecutionOptions(threads, Duration.ofMinutes(2), Duration.ofSeconds(30)))
        .withMemoryBudgetBytes(budget);
  }

  /** Every row rendered as text, in result order. */
  private static List<String> rows(QueryResults.Rows result) {
    List<String> rows = new ArrayList<>();
    for (long row = 0; row < result.rowCount(); row++) {
      StringBuilder line = new StringBuilder();
      for (int column = 0; column < result.columnCount(); column++) {
        if (column > 0) {
          line.append('|');
        }
        if (result.isNull(row, column)) {
          line.append("NULL");
          continue;
        }
        switch (result.columnType(column)) {
          case STRING -> line.append(result.getString(row, column));
          case BOOL -> line.append(result.getBoolean(row, column));
          default -> line.append(result.getLong(row, column));
        }
      }
      rows.add(line.toString());
    }
    return rows;
  }

  private static List<String> run(Connection connection, String query) {
    try (QueryResults.Rows result = QueryResults.materialize(connection.query(query))) {
      return rows(result);
    }
  }

  /** The bytes of the largest result batch of {@code query}. */
  private static long largestBatchBytes(Connection connection, String query) {
    long largest = 0;
    try (QueryResult result = connection.query(query)) {
      for (ResultBatch next = result.next(); next != null; next = result.next()) {
        try (ResultBatch batch = next) {
          largest = Math.max(largest, batch.retainedBytes());
        }
      }
    }
    return largest;
  }

  private static List<String> sorted(List<String> rows) {
    List<String> copy = new ArrayList<>(rows);
    copy.sort(null);
    return copy;
  }

  @Test
  @Timeout(60)
  void aSecondQueryReadsNoPageTheFirstLeftResident() {
    try (Database database = Database.open(NativeFixtures.bulkDatabase(), options(2, 1L << 30));
        Connection connection = database.connect()) {
      List<String> first = run(connection, KNOWS_QUERY);
      long loads = database.pageCacheStatus().loads();
      assertTrue(loads > 0);
      List<String> second = run(connection, KNOWS_QUERY);
      assertEquals(loads, database.pageCacheStatus().loads(), "the second query read no page");
      assertEquals(sorted(first), sorted(second));
      assertEquals(6159, second.size());
      assertEquals(0, database.pageCacheStatus().outstandingPins());
    }
  }

  @Test
  @Timeout(60)
  void workersShareFramesInsteadOfDuplicatingPages() {
    PageCacheStatus single;
    List<String> singleRows;
    try (Database database = Database.open(NativeFixtures.bulkDatabase(), options(1, 1L << 30));
        Connection connection = database.connect()) {
      singleRows = sorted(run(connection, BULK_QUERY));
      single = database.pageCacheStatus();
    }
    try (Database database = Database.open(NativeFixtures.bulkDatabase(), options(4, 1L << 30));
        Connection connection = database.connect()) {
      assertEquals(singleRows, sorted(run(connection, BULK_QUERY)));
      PageCacheStatus parallel = database.pageCacheStatus();
      assertEquals(single.loads(), parallel.loads(), "each page is loaded once");
      assertEquals(single.residentFrames(), parallel.residentFrames(), "one frame per page");
      assertEquals(0, parallel.missEvictions());
      assertEquals(0, parallel.outstandingPins());
    }
  }

  @Test
  @Timeout(60)
  void executionPressureEvictsUnpinnedFramesAndEvictedPagesReload() {
    try (Database database = Database.open(NativeFixtures.bulkDatabase(), options(1, 64 * MIB));
        Connection connection = database.connect()) {
      List<String> before = run(connection, KNOWS_QUERY);
      MemoryManager memory = database.memory();
      MemoryStatus warm = memory.status();
      long cacheBytes = warm.pool(MemoryPool.PAGE_CACHE).currentBytes();
      assertTrue(cacheBytes >= 256 * 1024, "the cache holds " + cacheBytes + " bytes");
      long free = memory.budgetBytes() - memory.totalBytes();
      long shortfall = cacheBytes / 2;
      MemoryManager.Holder hog = memory.createHolder("hog", MemoryPool.EXECUTION);
      long start = System.nanoTime();
      memory.reserve(hog, free + shortfall);
      assertTrue(System.nanoTime() - start < TimeUnit.SECONDS.toNanos(5));
      MemoryStatus pressed = memory.status();
      assertEquals(
          warm.pool(MemoryPool.EXECUTION).waitCount(),
          pressed.pool(MemoryPool.EXECUTION).waitCount(),
          "the reservation did not wait");
      assertEquals(
          warm.pool(MemoryPool.PAGE_CACHE).evictionCount() + 1,
          pressed.pool(MemoryPool.PAGE_CACHE).evictionCount());
      long evicted =
          pressed.pool(MemoryPool.PAGE_CACHE).evictedBytes()
              - warm.pool(MemoryPool.PAGE_CACHE).evictedBytes();
      assertTrue(
          evicted >= shortfall, "evicted " + evicted + " of the " + shortfall + " shortfall");
      assertEquals(
          cacheBytes - evicted, pressed.pool(MemoryPool.PAGE_CACHE).currentBytes(), "exact bytes");
      memory.release(hog, hog.bytes());

      long loads = database.pageCacheStatus().loads();
      List<String> after = run(connection, KNOWS_QUERY);
      assertTrue(database.pageCacheStatus().loads() > loads, "evicted pages were read again");
      assertEquals(sorted(before), sorted(after));
      assertEquals(0, database.pageCacheStatus().outstandingPins());
    }
  }

  @Test
  @Timeout(60)
  void aCancelledMultiWorkerQueryKeepsNoPin() throws Exception {
    try (Database database = Database.open(NativeFixtures.bulkDatabase(), options(4, 1L << 30));
        Connection connection = database.connect()) {
      PreparedStatement statement = connection.prepare(BULK_QUERY);
      AtomicBoolean done = new AtomicBoolean();
      CompletableFuture<QueryExecutionException> cancelled =
          CompletableFuture.supplyAsync(
              () -> {
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(40);
                try {
                  while (System.nanoTime() < deadline) {
                    try (QueryResults.Rows ignored =
                        QueryResults.materialize(connection.execute(statement))) {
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
      assertEquals(0, database.pageCacheStatus().outstandingPins());
      database.pageCache().evict(MemoryPool.PAGE_CACHE, Long.MAX_VALUE);
      assertEquals(0, database.pageCacheStatus().residentFrames(), "every page stays evictable");
      try (QueryResults.Rows result = QueryResults.materialize(connection.execute(statement))) {
        assertEquals(131_080, result.rowCount());
      }
      assertEquals(0, database.pageCacheStatus().outstandingPins());
    }
  }

  /** One fixture database, its manifest hash, and its queries. */
  private record Fixture(Path path, String sha256, List<String> queries) {}

  /** The first {@code "sha256"} value after {@code marker} in a fixture manifest. */
  private static String manifestHash(String relative, String marker) {
    try {
      String text = Files.readString(NativeFixtures.path(relative));
      int at = text.indexOf(marker);
      assertTrue(at >= 0, marker + " in " + relative);
      int key = text.indexOf("\"sha256\"", at);
      int start = text.indexOf('"', text.indexOf(':', key) + 1) + 1;
      return text.substring(start, text.indexOf('"', start));
    } catch (IOException e) {
      throw new IllegalStateException(e);
    }
  }

  private static String sha256(Path path) {
    try {
      return HexFormat.of()
          .formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(path)));
    } catch (IOException | NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }

  private static List<Fixture> fixtures() {
    Path root = NativeFixtures.root();
    return List.of(
        new Fixture(
            root.resolve("node-scan/scan-db/scan-db"),
            manifestHash("node-scan/node-scan-manifest.json", "\"path\": \"scan-db/scan-db\""),
            List.of("MATCH (p:person) RETURN p.id, p.i, p.b, p.s")),
        new Fixture(
            NativeFixtures.bulkDatabase(),
            manifestHash("csr-scan/csr-scan-manifest.json", "\"csr-scan-db/csr-scan-db\": {"),
            List.of(KNOWS_QUERY, BULK_QUERY)),
        new Fixture(
            root.resolve("indexes/index-db"),
            manifestHash("indexes/index-manifest.json", "\"path\": \"index-db\""),
            List.of(
                "MATCH (p:Person) WHERE p.ID = 123 RETURN p.ID, p.firstName, p.lastName",
                "MATCH (p:Person) RETURN p.ID, p.firstName")));
  }

  @Test
  @Timeout(240)
  void concurrentQueriesReturnTheirSequentialResultsUnderASmallPageCache() throws Exception {
    List<Fixture> fixtures = fixtures();
    int connectionsPerDatabase = 3;
    List<List<List<String>>> expected = new ArrayList<>();
    List<Long> budgets = new ArrayList<>();
    for (Fixture fixture : fixtures) {
      assertEquals(fixture.sha256(), sha256(fixture.path()), fixture.path().toString());
      List<List<String>> results = new ArrayList<>();
      long largestBatch = 0;
      long derived;
      try (Database database = Database.open(fixture.path(), options(1, 1L << 30));
          Connection connection = database.connect()) {
        for (String query : fixture.queries()) {
          results.add(sorted(run(connection, query)));
          largestBatch = Math.max(largestBatch, largestBatchBytes(connection, query));
        }
        derived = database.memoryStatus().pool(MemoryPool.DERIVED).highWaterBytes();
      }
      expected.add(results);
      // The budget must hold, whatever the consumers' speed, every execution's minimum and its
      // result batches in flight: the two the hand-off of one worker queues, the one the worker
      // fills, and the one its consumer holds. Each result stream also keeps the bytes of batches
      // its consumer already closed reserved until they reach the stream's retention cap (a
      // quarter of the query limit, here the budget) plus one region chunk, so three streams may
      // keep most of a budget sized without them. A slower consumer than that would otherwise leave
      // the page cache no block for its pins, and the scan would fail with the memory-limit
      // diagnostic, because an evictable pool is denied at once rather than waiting. Four blocks
      // remain for the pins. With the cap at a quarter of the budget, the budget that holds the
      // rest plus every stream's cap is four times the rest. The page cache is kept small by
      // evicting it between rounds below, not by squeezing the budget, which would make the
      // outcome depend on how fast each consumer drains its stream.
      long rest =
          derived
              + connectionsPerDatabase
                  * (Limits.WORKER_CREDIT_CHUNK_BYTES
                      + 4 * largestBatch
                      + ResultStreamRegion.Settings.DEFAULT_CHUNK_BYTES)
              + 4 * PAGE_CACHE_BLOCK_BYTES;
      long budget = Math.max(9 * MIB / 2, 4 * rest);
      long retained =
          connectionsPerDatabase
              * (ResultStreamRegion.Settings.defaults(budget).retentionCapBytes()
                  + ResultStreamRegion.Settings.DEFAULT_CHUNK_BYTES);
      assertTrue(
          budget
              >= rest
                  - connectionsPerDatabase * ResultStreamRegion.Settings.DEFAULT_CHUNK_BYTES
                  + retained,
          "budget " + budget + " holds " + rest + " and the streams' retained " + retained);
      budgets.add(budget);
    }
    ExecutorService executor =
        Executors.newFixedThreadPool(fixtures.size() * connectionsPerDatabase);
    List<Database> databases = new ArrayList<>();
    try {
      for (int f = 0; f < fixtures.size(); f++) {
        // The executions' floors and their streamed result batches press on the page cache.
        databases.add(Database.open(fixtures.get(f).path(), options(1, budgets.get(f))));
      }
      List<Future<?>> work = new ArrayList<>();
      for (int f = 0; f < fixtures.size(); f++) {
        Database database = databases.get(f);
        Fixture fixture = fixtures.get(f);
        List<List<String>> want = expected.get(f);
        for (int c = 0; c < connectionsPerDatabase; c++) {
          int offset = c;
          work.add(
              executor.submit(
                  () -> {
                    try (Connection connection = database.connect()) {
                      for (int round = 0; round < 3; round++) {
                        if (round > 0) {
                          // Every unpinned page leaves the cache while the other connections
                          // read, so later rounds reload pages under concurrent pins.
                          database.pageCache().evict(MemoryPool.PAGE_CACHE, Long.MAX_VALUE);
                        }
                        for (int q = 0; q < fixture.queries().size(); q++) {
                          int query = (q + offset) % fixture.queries().size();
                          assertEquals(
                              want.get(query),
                              sorted(run(connection, fixture.queries().get(query))),
                              fixture.queries().get(query));
                        }
                      }
                    }
                    return null;
                  }));
        }
      }
      for (Future<?> future : work) {
        future.get(200, TimeUnit.SECONDS);
      }
      for (Database database : databases) {
        PageCacheStatus status = database.pageCacheStatus();
        assertEquals(0, status.outstandingPins());
        MemoryStatus memory = database.memoryStatus();
        assertTrue(
            memory.pool(MemoryPool.PAGE_CACHE).currentBytes()
                <= memory.pool(MemoryPool.PAGE_CACHE).shareBytes());
      }
      long evictions = 0;
      for (Database database : databases) {
        evictions +=
            database.pageCacheStatus().missEvictions()
                + database.pageCacheStatus().budgetEvictions();
      }
      assertTrue(evictions > 0, "the small caches evicted frames");
    } finally {
      executor.shutdownNow();
      assertTrue(executor.awaitTermination(10, TimeUnit.SECONDS));
      for (Database database : databases) {
        database.close();
      }
    }
    for (Fixture fixture : fixtures) {
      assertEquals(fixture.sha256(), sha256(fixture.path()), fixture.path() + " was modified");
    }
  }
}
