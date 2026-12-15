package io.github.semyonsinchenko.ladybug4j.main;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryPool;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryStatus;
import io.github.semyonsinchenko.ladybug4j.main.testing.NativeFixtures;
import io.github.semyonsinchenko.ladybug4j.processor.QueryExecutionException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Statement-retained worker chunks: a prepared statement that runs more than once keeps its
 * workers' result-set and lookup chunks between executions. Every reused execution returns what a
 * fresh statement returns, also after a failed execution and when string outputs outgrow the
 * presized data; retained chunks cut the owners an execution creates, are released by the
 * database's DERIVED evictor without waiting, and are released with the database.
 */
class RetainedChunksTest {

  private static final String LOOKUP =
      "MATCH (a:Person {ID: $id})-[:knows]->(b:Person) RETURN b.ID, b.firstName, b.lastName";
  private static final String TWO_LOOKUPS =
      "MATCH (c:Comment {ID: $id})-[:commentHasCreator]->(p:Person),"
          + " (p)-[:personIsLocatedIn]->(pl:Place) RETURN p.firstName, c.content, pl.name";
  private static final String WIDE_STRINGS =
      "MATCH (c:Comment) WHERE c.length > $len RETURN c.ID, c.content";

  private static Path database() {
    return NativeFixtures.benchmarkDatabase();
  }

  /** The rows of {@code result} as sorted text, so row order does not matter. */
  private static List<String> rows(QueryResult result) {
    try (QueryResults.Rows rows = QueryResults.materialize(result)) {
      List<String> text = new ArrayList<>();
      for (Object[] row : rows.rows()) {
        text.add(Arrays.toString(row));
      }
      text.sort(null);
      return text;
    }
  }

  private static long owners(QueryResult result) {
    try (result) {
      while (true) {
        var batch = result.next();
        if (batch == null) {
          break;
        }
        batch.close();
      }
      assertTrue(result.awaitProductionEnded(Duration.ofSeconds(30).toNanos()));
      return result.profile().executionMemory().ownersAllocated();
    }
  }

  private static List<Long> keys(Connection connection, String query) {
    List<Long> keys = new ArrayList<>();
    try (QueryResults.Rows rows = QueryResults.materialize(connection.query(query))) {
      for (Object[] row : rows.rows()) {
        keys.add(((Number) row[0]).longValue());
      }
    }
    return keys;
  }

  /**
   * One query per operator that installs its outputs into the worker's result chunks: a node scan
   * with a hash join, a simple and a hash aggregate scan, an order-by scan and an accumulated-table
   * scan.
   */
  private static final List<String> SOURCE_SHAPES =
      List.of(
          "MATCH (p:Person)-[:knows]->(f:Person), (f)-[:personIsLocatedIn]->(pl:Place)"
              + " WHERE p.ID < $id RETURN f.firstName, pl.name",
          "MATCH (p:Person) WHERE p.ID < $id RETURN count(*), min(p.firstName)",
          "MATCH (p:Person) WHERE p.ID < $id RETURN p.gender, count(*)",
          "MATCH (p:Person) WHERE p.ID < $id RETURN p.firstName, p.ID ORDER BY p.ID DESC LIMIT 5",
          "OPTIONAL MATCH (p:Person) WHERE p.ID < $id RETURN p.lastName");

  @Test
  @Timeout(300)
  void sourceOperatorsKeepEveryWorkerSetAndTheirResults() {
    try (Database db = Database.open(database());
        Connection connection = db.connect()) {
      List<Long> people = keys(connection, "MATCH (p:Person) RETURN p.ID ORDER BY p.ID");
      for (String query : SOURCE_SHAPES) {
        PreparedStatement reused = connection.prepare(query);
        for (int run = 0; run < 6; run++) {
          long bound = people.get((run * 37 + 5) % people.size());
          QueryParameters parameters = QueryParameters.empty().withInt64("id", bound);
          assertEquals(
              rows(connection.execute(connection.prepare(query), parameters)),
              rows(connection.execute(reused, parameters)),
              query + " with id " + bound);
        }
        assertEquals(List.of(), reused.retainedCache().refusedWorkers(), query);
        assertTrue(reused.retainedCache().retainedBytes() > 0, query);
      }
    }
  }

  @Test
  @Timeout(300)
  void reusedExecutionsReturnWhatFreshStatementsReturn() {
    try (Database db = Database.open(database());
        Connection connection = db.connect()) {
      List<Long> people = keys(connection, "MATCH (p:Person) RETURN p.ID ORDER BY p.ID LIMIT 12");
      List<Long> comments =
          keys(connection, "MATCH (c:Comment) RETURN c.ID ORDER BY c.ID LIMIT 12");
      PreparedStatement lookup = connection.prepare(LOOKUP);
      PreparedStatement twoLookups = connection.prepare(TWO_LOOKUPS);
      PreparedStatement wide = connection.prepare(WIDE_STRINGS);
      // Keys in an order that alternates between hits with many, one and no rows, and repeats.
      for (int round = 0; round < 3; round++) {
        for (int i = 0; i < people.size(); i++) {
          long person = people.get((i * 5 + round) % people.size());
          QueryParameters byPerson = QueryParameters.empty().withInt64("id", person);
          assertEquals(
              rows(connection.execute(connection.prepare(LOOKUP), byPerson)),
              rows(connection.execute(lookup, byPerson)),
              "person " + person);
          long comment = comments.get((i * 7 + round) % comments.size());
          QueryParameters byComment = QueryParameters.empty().withInt64("id", comment);
          assertEquals(
              rows(connection.execute(connection.prepare(TWO_LOOKUPS), byComment)),
              rows(connection.execute(twoLookups, byComment)),
              "comment " + comment);
        }
        // Thousands of strings: the outputs outgrow the presized data, so the set is not kept.
        for (long length : new long[] {0, 150, 10}) {
          QueryParameters byLength = QueryParameters.empty().withInt64("len", length);
          assertEquals(
              rows(connection.execute(connection.prepare(WIDE_STRINGS), byLength)),
              rows(connection.execute(wide, byLength)),
              "length " + length);
        }
      }
    }
  }

  @Test
  @Timeout(120)
  void aRetainedLookupCreatesFewerOwners() {
    try (Database db = Database.open(database());
        Connection connection = db.connect()) {
      long person = keys(connection, "MATCH (p:Person) RETURN p.ID ORDER BY p.ID LIMIT 1").get(0);
      PreparedStatement lookup = connection.prepare(LOOKUP);
      QueryParameters values = QueryParameters.empty().withInt64("id", person);
      long first = owners(connection.execute(lookup, values));
      owners(connection.execute(lookup, values));
      long reused = owners(connection.execute(lookup, values));
      assertTrue(reused < first, "owners " + first + " -> " + reused);
      assertTrue(db.retainedChunks().retainedBytes() > 0, "the statement holds retained chunks");
    }
  }

  @Test
  @Timeout(120)
  void aFailedExecutionDiscardsItsChunks() {
    String divided =
        "MATCH (a:Person {ID: $id})-[:knows]->(b:Person) RETURN b.firstName, b.ID / $d";
    try (Database db = Database.open(database());
        Connection connection = db.connect()) {
      List<Long> people = keys(connection, "MATCH (p:Person)-[:knows]->(:Person) RETURN p.ID");
      long person = people.get(0);
      PreparedStatement statement = connection.prepare(divided);
      QueryParameters ok = QueryParameters.empty().withInt64("id", person).withInt64("d", 1);
      QueryParameters zero = QueryParameters.empty().withInt64("id", person).withInt64("d", 0);
      List<String> expected = rows(connection.execute(connection.prepare(divided), ok));
      assertEquals(expected, rows(connection.execute(statement, ok)));
      assertEquals(expected, rows(connection.execute(statement, ok)));
      assertThrows(QueryExecutionException.class, () -> rows(connection.execute(statement, zero)));
      assertEquals(expected, rows(connection.execute(statement, ok)));
      assertEquals(expected, rows(connection.execute(statement, ok)));
    }
  }

  /**
   * The registry is the database's {@code DERIVED} evictor; the manager asks it after the page
   * cache, so the evictor itself is driven here. It releases every idle chunk, never waits, and the
   * next execution allocates fresh chunks with the same result.
   */
  @Test
  @Timeout(120)
  void theEvictorReleasesIdleChunks() {
    try (Database db =
            Database.open(database(), TestDatabases.options(1, 256L << 20, Duration.ofSeconds(5)));
        Connection connection = db.connect()) {
      long person = keys(connection, "MATCH (p:Person) RETURN p.ID ORDER BY p.ID LIMIT 1").get(0);
      PreparedStatement lookup = connection.prepare(LOOKUP);
      QueryParameters values = QueryParameters.empty().withInt64("id", person);
      List<String> expected = rows(connection.execute(lookup, values));
      rows(connection.execute(lookup, values));
      rows(connection.execute(lookup, values));
      long retained = db.retainedChunks().retainedBytes();
      assertTrue(retained > 0);
      long derivedBefore = derivedBytes(db);
      long released = db.retainedChunks().evict(MemoryPool.DERIVED, Long.MAX_VALUE);
      assertEquals(retained, released);
      assertEquals(0, db.retainedChunks().retainedBytes(), "idle chunks evicted");
      assertEquals(derivedBefore - released, derivedBytes(db), "the bytes left the budget");
      assertEquals(0, db.retainedChunks().evict(MemoryPool.PAGE_CACHE, Long.MAX_VALUE));
      assertEquals(expected, rows(connection.execute(lookup, values)));
      assertEquals(expected, rows(connection.execute(lookup, values)));
    }
  }

  private static long derivedBytes(Database db) {
    for (MemoryStatus.PoolStatus pool : db.memory().status().pools()) {
      if (pool.pool() == MemoryPool.DERIVED) {
        return pool.currentBytes();
      }
    }
    throw new AssertionError("no DERIVED pool");
  }

  @Test
  @Timeout(120)
  void closingTheDatabaseReleasesEveryRetainedByte() {
    Database db = Database.open(database());
    try (Connection connection = db.connect()) {
      long person = keys(connection, "MATCH (p:Person) RETURN p.ID ORDER BY p.ID LIMIT 1").get(0);
      PreparedStatement lookup = connection.prepare(LOOKUP);
      QueryParameters values = QueryParameters.empty().withInt64("id", person);
      for (int i = 0; i < 4; i++) {
        rows(connection.execute(lookup, values));
      }
      assertTrue(db.retainedChunks().retainedBytes() > 0);
    }
    // The memory manager reports any holder with bytes left as a leak at close.
    db.close();
    assertEquals(0, db.memory().totalBytes());
  }
}
