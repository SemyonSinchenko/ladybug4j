package io.github.semyonsinchenko.ladybug4j.main.planner;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.catalog.CatalogEntry;
import io.github.semyonsinchenko.ladybug4j.catalog.CatalogSnapshot;
import io.github.semyonsinchenko.ladybug4j.common.compat.InternalId;
import io.github.semyonsinchenko.ladybug4j.main.Connection;
import io.github.semyonsinchenko.ladybug4j.main.Database;
import io.github.semyonsinchenko.ladybug4j.main.QueryResults;
import io.github.semyonsinchenko.ladybug4j.main.pipeline.PipelineFixture;
import io.github.semyonsinchenko.ladybug4j.processor.testing.InMemoryStorage;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * End-to-end {@code id()} semantics over the native {@code csr-deletes-db} fixture and the same
 * data held in memory. {@code id(a) <> id(b)} and {@code a <> b} compare internal IDs, so their
 * counts agree; {@code id(r)} is the relationship's internal ID. This also pins {@code =} and
 * {@code <>} over {@code INTERNAL_ID}, which were already registered (change 118, task 2.3).
 */
class IdFunctionQueriesTest {

  /** Two outgoing {@code dr} edges per {@code m}, so {@code a} and {@code b} share a source. */
  private static final String TWO_HOPS =
      "MATCH (a:del)<-[:dr]-(m:del)-[:dr]->(b:del) WHERE %s RETURN count(*)";

  @Test
  void idComparisonsReturnTheNativeCountsInBothChains() {
    String[] predicates = {"id(a) <> id(b)", "id(a) = id(b)", "a <> b"};
    long[] expected = {34, 12, 34};
    for (int i = 0; i < predicates.length; i++) {
      String query = TWO_HOPS.formatted(predicates[i]);
      assertEquals(expected[i], nativeCount(query), query);
      assertEquals(expected[i], inMemoryCount(query), query);
    }
  }

  @Test
  void relationshipIdsAreDistinctInternalIdsOfTheRelTable() {
    String query = "MATCH (a:del)-[r:dr]->(b:del) RETURN id(r)";
    long nativeTableId;
    List<InternalId> nativeIds;
    try (Database database =
            Database.open(PipelineFixture.fixture("csr-scan/csr-deletes-db/csr-deletes-db"));
        Connection connection = database.connect()) {
      nativeTableId = relTableId(database.catalog());
      nativeIds = internalIds(QueryResults.materialize(connection.query(query)));
    }
    InMemoryStorage storage = CsrDeletesInMemory.storage();
    long memoryTableId = relTableId(storage.catalog());
    List<InternalId> memoryIds =
        internalIds(InMemoryQueries.execute(storage, InMemoryStatistics.of(storage), query));
    for (List<InternalId> ids : List.of(nativeIds, memoryIds)) {
      assertEquals(12, ids.size());
      assertEquals(12, ids.stream().distinct().count());
      for (InternalId id : ids) {
        assertNotNull(id);
        assertNotEquals(InternalId.invalid(), id);
      }
    }
    assertTrue(nativeIds.stream().allMatch(id -> id.tableId() == nativeTableId));
    assertTrue(memoryIds.stream().allMatch(id -> id.tableId() == memoryTableId));
  }

  /** The internal-ID table ID of the {@code dr} rel table (its rel-table OID, not the group's). */
  private static long relTableId(CatalogSnapshot snapshot) {
    CatalogEntry group = snapshot.catalog().tableByName("dr");
    return ((CatalogEntry.RelGroupPayload) group.payload())
        .relTableInfos()
        .getFirst()
        .relTableOid();
  }

  private static long nativeCount(String query) {
    try (Database database =
            Database.open(PipelineFixture.fixture("csr-scan/csr-deletes-db/csr-deletes-db"));
        Connection connection = database.connect();
        QueryResults.Rows rows = QueryResults.materialize(connection.query(query))) {
      assertEquals(1, rows.rowCount(), query);
      return rows.getLong(0, 0);
    }
  }

  private static long inMemoryCount(String query) {
    InMemoryStorage storage = CsrDeletesInMemory.storage();
    List<List<Object>> rows =
        InMemoryQueries.execute(storage, InMemoryStatistics.of(storage), query);
    assertEquals(1, rows.size(), query);
    return ((Number) rows.get(0).get(0)).longValue();
  }

  /** The internal IDs of a one-column result from either chain. */
  private static List<InternalId> internalIds(QueryResults.Rows rows) {
    if (rows.rows().isEmpty()) {
      return List.of();
    }
    List<InternalId> ids = new ArrayList<>();
    for (long row = 0; row < rows.rowCount(); row++) {
      ids.add(rows.getInternalId(row, 0));
    }
    return ids;
  }

  /** The internal IDs of a one-column result produced by the in-memory chain. */
  private static List<InternalId> internalIds(List<List<Object>> rows) {
    List<InternalId> ids = new ArrayList<>();
    for (List<Object> row : rows) {
      ids.add((InternalId) row.get(0));
    }
    return ids;
  }
}
