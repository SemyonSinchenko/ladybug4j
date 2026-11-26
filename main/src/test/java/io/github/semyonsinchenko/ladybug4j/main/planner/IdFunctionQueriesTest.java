package io.github.semyonsinchenko.ladybug4j.main.planner;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.catalog.CatalogEntry;
import io.github.semyonsinchenko.ladybug4j.catalog.CatalogSnapshot;
import io.github.semyonsinchenko.ladybug4j.common.compat.InternalId;
import io.github.semyonsinchenko.ladybug4j.processor.testing.InMemoryStorage;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * End-to-end {@code id()} semantics over the data of the native {@code csr-deletes-db} fixture held
 * in memory ({@link CsrDeletesInMemory}), whose counts are hand-counted from its edge list. {@code
 * id(a) <> id(b)} and {@code a <> b} compare internal IDs, so their counts agree; {@code id(r)} is
 * the relationship's internal ID. This also pins {@code =} and {@code <>} over {@code INTERNAL_ID},
 * which were already registered (change 118, task 2.3).
 */
class IdFunctionQueriesTest {

  /** Two outgoing {@code dr} edges per {@code m}, so {@code a} and {@code b} share a source. */
  private static final String TWO_HOPS =
      "MATCH (a:del)<-[:dr]-(m:del)-[:dr]->(b:del) WHERE %s RETURN count(*)";

  @Test
  void idComparisonsReturnTheHandCountedCounts() {
    String[] predicates = {"id(a) <> id(b)", "id(a) = id(b)", "a <> b"};
    long[] expected = {34, 12, 34};
    for (int i = 0; i < predicates.length; i++) {
      String query = TWO_HOPS.formatted(predicates[i]);
      assertEquals(expected[i], inMemoryCount(query), query);
    }
  }

  @Test
  void relationshipIdsAreDistinctInternalIdsOfTheRelTable() {
    String query = "MATCH (a:del)-[r:dr]->(b:del) RETURN id(r)";
    InMemoryStorage storage = CsrDeletesInMemory.storage();
    long memoryTableId = relTableId(storage.catalog());
    List<InternalId> memoryIds =
        internalIds(InMemoryQueries.execute(storage, InMemoryStatistics.of(storage), query));
    assertEquals(12, memoryIds.size());
    assertEquals(12, memoryIds.stream().distinct().count());
    for (InternalId id : memoryIds) {
      assertNotNull(id);
      assertNotEquals(InternalId.invalid(), id);
    }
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

  private static long inMemoryCount(String query) {
    InMemoryStorage storage = CsrDeletesInMemory.storage();
    List<List<Object>> rows =
        InMemoryQueries.execute(storage, InMemoryStatistics.of(storage), query);
    assertEquals(1, rows.size(), query);
    return ((Number) rows.get(0).get(0)).longValue();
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
