package io.github.semyonsinchenko.ladybug4j.main;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryManager;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryPool;
import io.github.semyonsinchenko.ladybug4j.main.testing.NativeFixtures;
import io.github.semyonsinchenko.ladybug4j.processor.ExecutionOptions;
import io.github.semyonsinchenko.ladybug4j.storage.spi.NodeTableSource;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Scenarios of "Plan cache by query text" over the committed benchmark and index fixtures: which
 * preparations take a cached plan, which plan again, and the bound.
 */
@Timeout(120)
class PlanCacheTest {

  private static final String BY_ID = "MATCH (p:Person) WHERE p.ID = $id RETURN p.firstName";

  private static Database open(int planCacheEntries) {
    return Database.open(
        NativeFixtures.benchmarkDatabase(),
        TestDatabases.options(2, 1L << 30, Duration.ofSeconds(20))
            .withPlanCacheEntries(planCacheEntries));
  }

  private static List<Object[]> rows(QueryResult result) {
    return QueryResults.materialize(result).rows();
  }

  private static QueryParameters id(long value) {
    return QueryParameters.empty().withInt64("id", value);
  }

  @Test
  void anotherConnectionReusesThePlan() {
    try (Database database = open(DatabaseOptions.DEFAULT_PLAN_CACHE_ENTRIES);
        Connection first = database.connect();
        Connection second = database.connect()) {
      List<Object[]> people = rows(first.query("MATCH (p:Person) RETURN p.ID, p.firstName"));
      PlanCache cache = database.planCache();
      long plannings = cache.plannings();
      long hits = cache.hits();
      PreparedStatement a = first.prepare(BY_ID, id((Long) people.get(0)[0]));
      assertEquals(plannings + 1, cache.plannings());
      assertEquals(people.get(0)[1], rows(first.execute(a)).getFirst()[0]);
      PreparedStatement b = second.prepare(BY_ID, id((Long) people.get(1)[0]));
      assertEquals(plannings + 1, cache.plannings(), "the second connection plans nothing");
      assertEquals(hits + 1, cache.hits(), "one preparation served from the cache");
      assertSame(a.plan(), b.plan());
      assertEquals(people.get(1)[1], rows(second.execute(b)).getFirst()[0]);
      assertEquals(1, b.plannings(), "a cached form counts as the statement's planning");
    }
  }

  @Test
  void otherTypesZonesAndValueDependentPlansMiss() {
    try (Database database = open(DatabaseOptions.DEFAULT_PLAN_CACHE_ENTRIES);
        Connection connection = database.connect()) {
      PlanCache cache = database.planCache();
      String echo = "RETURN $x";
      long plannings = cache.plannings();
      connection.prepare(echo, QueryParameters.empty().withInt64("x", 1));
      connection.prepare(echo, QueryParameters.empty().withString("x", "a"));
      assertEquals(plannings + 2, cache.plannings(), "another type plans");
      connection.prepare(echo, QueryParameters.empty().withString("x", "b"));
      connection.prepare(echo, QueryParameters.empty().withInt64("x", 2));
      assertEquals(plannings + 2, cache.plannings(), "both types are cached");

      connection.setTimeZone("Europe/Berlin");
      List<Object[]> zone = rows(connection.query("RETURN current_timezone()"));
      assertEquals("Europe/Berlin", zone.getFirst()[0]);
      connection.setTimeZone("UTC");
      assertEquals("UTC", rows(connection.query("RETURN current_timezone()")).getFirst()[0]);
      long afterZones = cache.plannings();
      rows(connection.query("RETURN current_timezone()"));
      assertEquals(afterZones, cache.plannings(), "each zone has its own cached form");

      String limited = "MATCH (p:Person) RETURN p.ID LIMIT $n";
      long beforeLimit = cache.plannings();
      long hitsBeforeLimit = cache.hits();
      for (int n = 1; n <= 3; n++) {
        assertEquals(
            n, rows(connection.query(limited, QueryParameters.empty().withInt64("n", n))).size());
      }
      assertTrue(cache.plannings() >= beforeLimit + 3, "a parameter LIMIT plans every time");
      assertEquals(hitsBeforeLimit, cache.hits(), "a parameter LIMIT is never cached");
    }
  }

  @Test
  void parsedOnlyEntriesAndFailuresAreNotPlans() {
    try (Database database = open(DatabaseOptions.DEFAULT_PLAN_CACHE_ENTRIES);
        Connection connection = database.connect()) {
      PlanCache cache = database.planCache();
      long plannings = cache.plannings();
      PreparedStatement unplanned = connection.prepare(BY_ID);
      assertEquals(0, unplanned.plannings(), "no values, no plan");
      assertEquals(1, cache.size(), "the parsed statement is cached");
      connection.prepare(BY_ID, id(0));
      assertEquals(plannings + 1, cache.plannings());
      String failing = "MATCH (a:NoSuchLabel) RETURN a.ID";
      RuntimeException firstFailure =
          assertThrows(RuntimeException.class, () -> connection.prepare(failing));
      RuntimeException secondFailure =
          assertThrows(RuntimeException.class, () -> connection.prepare(failing));
      assertEquals(firstFailure.getMessage(), secondFailure.getMessage());
    }
  }

  @Test
  void zeroEntriesPlanEveryTimeAndTheBoundEvictsTheLeastRecent() {
    try (Database database = open(0);
        Connection connection = database.connect()) {
      PlanCache cache = database.planCache();
      connection.prepare("RETURN 1");
      connection.prepare("RETURN 1");
      assertEquals(2, cache.plannings());
      assertEquals(0, cache.hits());
      assertEquals(0, cache.size());
    }
    try (Database database = open(2);
        Connection connection = database.connect()) {
      PlanCache cache = database.planCache();
      long plannings = cache.plannings();
      for (String text : List.of("RETURN 1", "RETURN 2", "RETURN 3", "RETURN 1")) {
        connection.prepare(text);
      }
      assertEquals(plannings + 4, cache.plannings(), "A was evicted by C");
      connection.prepare("RETURN 3");
      assertEquals(plannings + 4, cache.plannings(), "C stayed");
      assertEquals(2, cache.size());
    }
  }

  @Test
  void theStatusCountsHitsAndMissesByReason() {
    try (Database database = open(DatabaseOptions.DEFAULT_PLAN_CACHE_ENTRIES);
        Connection connection = database.connect()) {
      PlanCacheStatus before = database.planCacheStatus();
      String echo = "RETURN $x";
      connection.prepare(echo, QueryParameters.empty().withInt64("x", 1));
      connection.prepare(echo, QueryParameters.empty().withInt64("x", 2));
      connection.prepare(echo, QueryParameters.empty().withString("x", "a"));
      String limited = "MATCH (p:Person) RETURN p.ID LIMIT $n";
      connection.prepare(limited, QueryParameters.empty().withInt64("n", 1));
      connection.prepare(limited, QueryParameters.empty().withInt64("n", 2));
      PlanCacheStatus after = database.planCacheStatus();
      assertEquals(before.hits() + 1, after.hits(), "the second INT64 echo");
      assertEquals(
          before.newTextMisses() + 2, after.newTextMisses(), "the first echo and first LIMIT");
      assertEquals(before.newSignatureMisses() + 1, after.newSignatureMisses(), "the STRING echo");
      assertEquals(
          before.valueDependentMisses() + 1,
          after.valueDependentMisses(),
          "the second LIMIT: its plan reads the parameter value");
      assertEquals(before.statisticsMisses(), after.statisticsMisses());
      assertEquals(before.plannings() + 4, after.plannings());
      assertEquals(database.planCache().plannings(), after.plannings());
      assertEquals(before.texts() + 2, after.texts());
    }
  }

  @Test
  void aNegativeBoundIsRejected() {
    assertThrows(
        IllegalArgumentException.class, () -> DatabaseOptions.defaults().withPlanCacheEntries(-1));
  }

  @Test
  void closingTheDatabaseEmptiesTheCache() {
    Database database = open(DatabaseOptions.DEFAULT_PLAN_CACHE_ENTRIES);
    PlanCache cache = database.planCache();
    try (Connection connection = database.connect()) {
      connection.prepare("RETURN 1");
      assertEquals(1, cache.size());
    }
    database.close();
    assertEquals(0, cache.size());
  }

  /**
   * An index whose access mode changed after a plan was cached plans again: a rebuild the {@code
   * DERIVED} share denies turns the primary key into a scan, and the retry after the back-off
   * rebuilds it.
   */
  @Test
  @Timeout(60)
  void aChangedIndexModePlansAgain() throws Exception {
    String query = "MATCH (n:StringPk) WHERE n.ID = 'beta' RETURN n.ID, n.value";
    try (Database database =
            Database.open(
                NativeFixtures.path("indexes/index-db"),
                DatabaseOptions.defaults()
                    .withExecution(
                        new ExecutionOptions(1, Duration.ofMinutes(2), Duration.ofSeconds(30)))
                    .withMemoryBudgetBytes(64L << 20)
                    .withMemoryWaitTimeout(Duration.ofSeconds(20)));
        Connection connection = database.connect()) {
      PlanCache cache = database.planCache();
      rows(connection.query("MATCH (n:StringPk) RETURN count(*)"));
      MemoryManager memory = database.memory();
      MemoryManager.Holder hog = memory.createHolder("derived hog", MemoryPool.DERIVED);
      memory.reserve(
          hog, memory.shareBytes(MemoryPool.DERIVED) - memory.currentBytes(MemoryPool.DERIVED));
      long started = System.nanoTime();
      long plannings = cache.plannings();
      assertEquals("beta", rows(connection.query(query)).getFirst()[0]);
      assertEquals(plannings + 1, cache.plannings());
      long tableId = -1;
      for (NodeTableSource table : database.storage().nodeTables().values()) {
        if (table.tableName().equals("StringPk")) {
          tableId = table.tableId();
        }
      }
      String reason = database.indexDescriptors(tableId).getFirst().accessPath().reason();
      assertTrue(reason.startsWith("rebuild denied; retry after "), reason);
      memory.release(hog, hog.bytes());
      hog.close();
      boolean beforeBackOff = false;
      if (System.nanoTime() - started < TimeUnit.SECONDS.toNanos(1)) {
        assertEquals("beta", rows(connection.query(query)).getFirst()[0]);
        beforeBackOff = System.nanoTime() - started < TimeUnit.SECONDS.toNanos(1);
      }
      if (beforeBackOff) {
        assertEquals(plannings + 2, cache.plannings(), "the denied rebuild changed the mode");
      }
      long waitNanos = TimeUnit.SECONDS.toNanos(1) - (System.nanoTime() - started);
      if (waitNanos > 0) {
        Thread.sleep(TimeUnit.NANOSECONDS.toMillis(waitNanos) + 50);
      }
      long beforeRetry = cache.plannings();
      try (QueryResults.Rows result = QueryResults.materialize(connection.query(query))) {
        assertEquals("beta", result.getString(0, 0));
        assertTrue(result.renderProfile().contains("indexMode=REBUILT"), result.renderProfile());
      }
      if (beforeBackOff) {
        assertEquals(beforeRetry + 1, cache.plannings(), "the retried rebuild changed the mode");
        assertTrue(
            database.planCacheStatus().statisticsMisses() >= 2,
            "both mode changes missed on statistics");
      }
      long afterRetry = cache.plannings();
      rows(connection.query(query));
      assertEquals(afterRetry, cache.plannings(), "an unchanged mode reuses the plan");
    }
  }
}
