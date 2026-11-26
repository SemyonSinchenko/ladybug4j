package io.github.semyonsinchenko.ladybug4j.main.graph;

import static io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog.property;
import static org.junit.jupiter.api.Assertions.assertEquals;

import io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.main.planner.InMemoryQueries;
import io.github.semyonsinchenko.ladybug4j.main.planner.InMemoryStatistics;
import io.github.semyonsinchenko.ladybug4j.processor.testing.InMemoryStorage;
import io.github.semyonsinchenko.ladybug4j.storage.InMemoryTables;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Properties absent from some scanned tables (design I18 of change 113), end to end over in-memory
 * tables shaped like the P, Q, KNOWS and LIKES tables of {@code graph-values-db}: a multi-table
 * node scan and a multi-table extend read a property only some tables store as null for the others,
 * including when the first scanned table lacks it and when a pushed predicate names it. The rows
 * follow the graph-values section of {@code tools/generate-csr-scan-fixtures.py}; LIKES holds only
 * its P-to-Q pairs, the ones a {@code (a:P)-[:LIKES]->(b)} pattern reaches.
 */
class AbsentPropertyQueriesTest {

  private static final int P_ROWS = 2500;
  private static final int Q_ROWS = 40;

  private static final InMemoryStorage STORAGE = storage();

  /**
   * P row i: id i, age null when i % 5 == 1, else 20 + i % 50. Q row i: id 1000 + i and {@link
   * #qFlag}. KNOWS from every seventh P row i to (i + 1) and (i + 3) modulo the P rows, since null
   * when (i + d) % 10 == 0, else 2010-02-((i % 28) + 1). LIKES from P row i to Q row i % 40 for
   * every fifth i below 200, note "pq" + i.
   */
  private static InMemoryStorage storage() {
    TestCatalog schema =
        new TestCatalog()
            .node(
                "P",
                "id",
                property("id", LogicalTypeId.INT64),
                property("age", LogicalTypeId.INT64))
            .node(
                "Q",
                "id",
                property("id", LogicalTypeId.INT64),
                property("flag", LogicalTypeId.BOOL))
            .rel(
                "KNOWS",
                "P",
                "P",
                property("since", LogicalTypeId.DATE),
                property("w", LogicalTypeId.INT64))
            .rel(
                "LIKES",
                "P",
                "Q",
                property("w", LogicalTypeId.INT64),
                property("note", LogicalTypeId.STRING));
    Object[] pIds = new Object[P_ROWS];
    Object[] ages = new Object[P_ROWS];
    for (int i = 0; i < P_ROWS; i++) {
      pIds[i] = (long) i;
      ages[i] = i % 5 == 1 ? null : (long) (20 + i % 50);
    }
    Object[] qIds = new Object[Q_ROWS];
    Object[] flags = new Object[Q_ROWS];
    for (int i = 0; i < Q_ROWS; i++) {
      qIds[i] = (long) (1000 + i);
      flags[i] = qFlag(i);
    }
    InMemoryTables.Builder builder =
        InMemoryTables.builder(schema)
            .column("P", "id", pIds)
            .column("P", "age", ages)
            .column("Q", "id", qIds)
            .column("Q", "flag", flags);
    for (int i = 0; i < P_ROWS; i += 7) {
      for (int d : new int[] {1, 3}) {
        LocalDate since = (i + d) % 10 == 0 ? null : LocalDate.of(2010, 2, (i % 28) + 1);
        Long w = (i + d) % 8 == 5 ? null : (long) (i * 10 + d);
        builder.edge("KNOWS", i, (i + d) % P_ROWS, since, w);
      }
    }
    for (int i = 0; i < 200; i += 5) {
      builder.edge("LIKES", i, i % Q_ROWS, i % 3 == 0 ? null : (long) i, "pq" + i);
    }
    return InMemoryStorage.of(builder.build());
  }

  private static List<List<Object>> query(String cypher) {
    return InMemoryQueries.execute(STORAGE, InMemoryStatistics.of(STORAGE), cypher);
  }

  private static List<String> sorted(List<List<Object>> rows) {
    List<String> strings = new ArrayList<>();
    for (List<Object> row : rows) {
      strings.add(row.toString());
    }
    strings.sort(null);
    return strings;
  }

  /** Q row i: id 1000 + i, flag null when i % 5 == 2, else true for even i. */
  private static Boolean qFlag(int i) {
    return i % 5 == 2 ? null : i % 2 == 0;
  }

  @Test
  void aMultiLabelNodeScanReadsAPropertyOnlyQStoresAsNullForP() {
    List<List<Object>> expected = new ArrayList<>();
    for (int i = 0; i < P_ROWS; i++) {
      Long age = i % 5 == 1 ? null : (long) (20 + i % 50);
      expected.add(Arrays.asList((long) i, null, age));
    }
    for (int i = 0; i < Q_ROWS; i++) {
      expected.add(Arrays.asList((long) (1000 + i), qFlag(i), null));
    }
    assertEquals(sorted(expected), sorted(query("MATCH (n:P:Q) RETURN n.id, n.flag, n.age")));
  }

  @Test
  void aPredicateOnAPropertyOnlyQStoresIsNotPushedIntoP() {
    List<List<Object>> expected = new ArrayList<>();
    for (int i = 0; i < Q_ROWS; i++) {
      if (Boolean.TRUE.equals(qFlag(i))) {
        expected.add(List.of((long) (1000 + i)));
      }
    }
    assertEquals(sorted(expected), sorted(query("MATCH (n:P:Q) WHERE n.flag = true RETURN n.id")));
    // P stores age (null when i % 5 == 1); Q does not, so no Q row passes.
    assertEquals(List.of(List.of(2000L)), query("MATCH (n:P:Q) WHERE n.age >= 0 RETURN count(*)"));
  }

  @Test
  void aMultiTableExtendReadsEachRelationshipPropertyAsNullWhereItsTableLacksIt() {
    List<List<Object>> expected = new ArrayList<>();
    for (int i = 0; i < P_ROWS; i += 7) {
      for (int d : new int[] {1, 3}) {
        Long since = (i + d) % 10 == 0 ? null : LocalDate.of(2010, 2, (i % 28) + 1).toEpochDay();
        expected.add(Arrays.asList((long) i, (long) ((i + d) % P_ROWS), since, null));
      }
    }
    for (int i = 0; i < 200; i += 5) {
      expected.add(Arrays.asList((long) i, (long) (1000 + i % Q_ROWS), null, "pq" + i));
    }
    assertEquals(
        sorted(expected),
        sorted(query("MATCH (a:P)-[r:KNOWS|LIKES]->(b) RETURN a.id, b.id, r.since, r.note")));
  }
}
