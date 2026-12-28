package io.github.semyonsinchenko.ladybug4j.main.graph;

import static io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog.property;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.binder.Binder;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundRegularQuery;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundStatement;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundValue;
import io.github.semyonsinchenko.ladybug4j.catalog.CatalogSnapshot;
import io.github.semyonsinchenko.ladybug4j.catalog.LogicalTypeFrame;
import io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog;
import io.github.semyonsinchenko.ladybug4j.codegen.CodegenBackend;
import io.github.semyonsinchenko.ladybug4j.codegen.CodegenOptions;
import io.github.semyonsinchenko.ladybug4j.codegen.StatementStages;
import io.github.semyonsinchenko.ladybug4j.common.compat.InternalId;
import io.github.semyonsinchenko.ladybug4j.common.contract.Limits;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.testing.NestedTestValues;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.function.FunctionRegistry;
import io.github.semyonsinchenko.ladybug4j.main.binder.BinderFixtures;
import io.github.semyonsinchenko.ladybug4j.main.pipeline.PipelineFixture;
import io.github.semyonsinchenko.ladybug4j.main.planner.InMemoryQueries;
import io.github.semyonsinchenko.ladybug4j.main.planner.InMemoryStatistics;
import io.github.semyonsinchenko.ladybug4j.optimizer.Optimizer;
import io.github.semyonsinchenko.ladybug4j.optimizer.estimate.PlannerStatistics;
import io.github.semyonsinchenko.ladybug4j.parser.Parser;
import io.github.semyonsinchenko.ladybug4j.planner.PlanRewrites;
import io.github.semyonsinchenko.ladybug4j.planner.Planner;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalPlan;
import io.github.semyonsinchenko.ladybug4j.processor.ExecutionContext;
import io.github.semyonsinchenko.ladybug4j.processor.ExecutionOptions;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalMapper;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalOperatorType;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalPlan;
import io.github.semyonsinchenko.ladybug4j.processor.Pipeline;
import io.github.semyonsinchenko.ladybug4j.processor.QueryExecutionException;
import io.github.semyonsinchenko.ladybug4j.processor.QueryProfile;
import io.github.semyonsinchenko.ladybug4j.processor.ResultBatches;
import io.github.semyonsinchenko.ladybug4j.processor.TaskScheduler;
import io.github.semyonsinchenko.ladybug4j.processor.scan.StorageView;
import io.github.semyonsinchenko.ladybug4j.processor.testing.InMemoryStorage;
import io.github.semyonsinchenko.ladybug4j.processor.testing.RowReferenceEvaluator;
import io.github.semyonsinchenko.ladybug4j.processor.testing.TestConstants;
import io.github.semyonsinchenko.ladybug4j.storage.InMemoryTables;
import io.github.semyonsinchenko.ladybug4j.storage.model.ColumnPredicateSet;
import io.github.semyonsinchenko.ladybug4j.storage.model.IndexDescriptor;
import io.github.semyonsinchenko.ladybug4j.storage.model.ScanMetrics;
import io.github.semyonsinchenko.ladybug4j.storage.model.ScanRowFilter;
import io.github.semyonsinchenko.ladybug4j.storage.spi.IndexProbeContext;
import io.github.semyonsinchenko.ladybug4j.storage.spi.NodeOffsetMask;
import io.github.semyonsinchenko.ladybug4j.storage.spi.NodeTableScan;
import io.github.semyonsinchenko.ladybug4j.storage.spi.NodeTableSource;
import io.github.semyonsinchenko.ladybug4j.storage.spi.ProviderMemory;
import io.github.semyonsinchenko.ladybug4j.storage.spi.ReadSnapshot;
import io.github.semyonsinchenko.ladybug4j.storage.transaction.Transaction;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Node and relationship values over in-memory tables, end to end through binding, planning, the
 * pattern evaluator, hash-aggregate payloads and the result collector, with hand-derived expected
 * values. Table IDs follow declaration order: {@code P} 0, {@code Q} 1, {@code KNOWS} 2 (one
 * table), and the {@code LIKES} group 3 whose table is 4.
 *
 * <p>A second graph has many {@code A} nodes (table 0) pointing through {@code TO} (table 2) to few
 * {@code B} nodes (table 1) with STRING, INT32 and LIST properties, so a group or a relationship
 * value sees several rows per key and nested payloads.
 */
@Timeout(120)
class GraphValueQueriesTest {

  private static final int P_ROWS = 2500;
  private static InMemoryTables tables;
  private static InMemoryStorage storage;

  private static final int A_ROWS = 6000;
  private static final int B_ROWS = 50;
  private static InMemoryTables fanInTables;
  private static InMemoryStorage fanIn;

  /** The {@code TO} edges in insertion (and {@code _ID} offset) order. */
  private static final List<long[]> TO_EDGES = new ArrayList<>();

  private static final int S_ROWS = 3000;
  private static final int M_ROWS = 30;
  private static InMemoryTables floatTables;
  private static InMemoryStorage floats;

  /** The {@code R} edges of the floating-point graph in insertion (and {@code _ID}) order. */
  private static final List<long[]> R_EDGES = new ArrayList<>();

  @BeforeAll
  static void createTables() {
    CatalogSnapshot catalog =
        new TestCatalog()
            .node(
                "P",
                "id",
                property("id", LogicalTypeId.INT64),
                property("name", LogicalTypeId.STRING),
                property("score", LogicalTypeId.INT32))
            .node(
                "Q",
                "id",
                property("id", LogicalTypeId.INT64),
                property("born", LogicalTypeId.DATE),
                property("name", LogicalTypeId.STRING))
            .rel("KNOWS", "P", "P", property("w", LogicalTypeId.INT64))
            .rel("LIKES", "P", "Q", property("w", LogicalTypeId.INT64))
            .rel("SEES", "P", "Q", property("note", LogicalTypeId.STRING))
            .build();
    InMemoryTables.Builder builder = InMemoryTables.builder(catalog);
    Object[] ids = new Object[P_ROWS];
    Object[] names = new Object[P_ROWS];
    Object[] scores = new Object[P_ROWS];
    for (int i = 0; i < P_ROWS; i++) {
      ids[i] = (long) i;
      names[i] = i % 7 == 3 ? null : "p" + i;
      scores[i] = i % 5 == 1 ? null : i % 11;
    }
    builder.column("P", "id", ids).column("P", "name", names).column("P", "score", scores);
    builder
        .column("Q", "id", 5000L, 5001L)
        .column("Q", "born", java.time.LocalDate.ofEpochDay(10), null)
        .column("Q", "name", "q0", null);
    builder.edge("KNOWS", 0, 1, 5L).edge("KNOWS", 0, 2, (Object) null).edge("KNOWS", 3, 1, 7L);
    builder.edge("LIKES", 1, 0, 9L).edge("LIKES", 2, 1, (Object) null);
    builder.edge("SEES", 4, 1, "n4");
    tables = builder.build();
    storage = InMemoryStorage.of(tables);
    createFanIn();
    createFloats();
  }

  /**
   * Many {@code S} nodes (table 0) point through {@code R} (table 2) to few {@code M} nodes (table
   * 1) with DOUBLE and FLOAT properties and nulls; {@code R} has a DOUBLE property.
   */
  private static void createFloats() {
    CatalogSnapshot catalog =
        new TestCatalog()
            .node("S", "id", property("id", LogicalTypeId.INT64))
            .node(
                "M",
                "id",
                property("id", LogicalTypeId.INT64),
                property("d", LogicalTypeId.DOUBLE),
                property("f", LogicalTypeId.FLOAT))
            .rel("R", "S", "M", property("x", LogicalTypeId.DOUBLE))
            .build();
    InMemoryTables.Builder builder = InMemoryTables.builder(catalog);
    Object[] sIds = new Object[S_ROWS];
    for (int i = 0; i < S_ROWS; i++) {
      sIds[i] = (long) i;
    }
    builder.column("S", "id", sIds);
    Object[] ids = new Object[M_ROWS];
    Object[] ds = new Object[M_ROWS];
    Object[] fs = new Object[M_ROWS];
    for (int j = 0; j < M_ROWS; j++) {
      List<Object> m = mProperties(j);
      ids[j] = m.get(0);
      ds[j] = m.get(1);
      fs[j] = m.get(2);
    }
    builder.column("M", "id", ids).column("M", "d", ds).column("M", "f", fs);
    // Every S points to M (s % 23); every other S also to M (25 + s % 3). M 23, 24 and 28, 29
    // have no incoming edge.
    for (int s = 0; s < S_ROWS; s++) {
      addR(builder, s, s % 23);
      if (s % 2 == 0) {
        addR(builder, s, 25 + s % 3);
      }
    }
    floatTables = builder.build();
    floats = InMemoryStorage.of(floatTables);
  }

  private static void addR(InMemoryTables.Builder builder, int s, int m) {
    int k = R_EDGES.size();
    R_EDGES.add(new long[] {s, m});
    builder.edge("R", s, m, rX(k));
  }

  /** M row {@code j}: id, d (DOUBLE), f (FLOAT), with nulls, negatives and fractions. */
  private static List<Object> mProperties(int j) {
    return java.util.Arrays.asList(
        2000L + j, j % 4 == 1 ? null : j * 1.25 - 7, j % 6 == 2 ? null : j * -0.5f);
  }

  /** R edge {@code k}: x (DOUBLE), with nulls. */
  private static Double rX(int k) {
    return k % 5 == 0 ? null : k * 0.1;
  }

  /**
   * The value of M row {@code j} as read back; {@link NestedTestValues} reads fixed-width leaves by
   * width, so DOUBLE and FLOAT fields are their raw IEEE bits.
   */
  private static NestedTestValues.Struct m(int j) {
    List<Object> properties = mProperties(j);
    return NestedTestValues.struct(
        new InternalId(1, j),
        "M",
        properties.get(0),
        bits(properties.get(1)),
        bits(properties.get(2)));
  }

  /** The value of R edge {@code k} as read back, with the DOUBLE field as raw bits. */
  private static NestedTestValues.Struct r(int k) {
    long[] edge = R_EDGES.get(k);
    return NestedTestValues.struct(
        new InternalId(0, edge[0]),
        new InternalId(1, edge[1]),
        "R",
        new InternalId(2, k),
        bits(rX(k)));
  }

  private static Object bits(Object value) {
    return switch (value) {
      case null -> null;
      case Double d -> Double.doubleToRawLongBits(d);
      case Float f -> Float.floatToRawIntBits(f);
      default -> throw new AssertionError(value);
    };
  }

  private static void createFanIn() {
    CatalogSnapshot catalog =
        new TestCatalog()
            .node("A", "id", property("id", LogicalTypeId.INT64))
            .node(
                "B",
                "id",
                property("id", LogicalTypeId.INT64),
                property("name", LogicalTypeId.STRING),
                property("score", LogicalTypeId.INT32),
                property("tags", LogicalType.list(LogicalType.STRING)))
            .rel(
                "TO",
                "A",
                "B",
                property("w", LogicalTypeId.INT32),
                property("note", LogicalTypeId.STRING))
            .build();
    InMemoryTables.Builder builder = InMemoryTables.builder(catalog);
    Object[] aIds = new Object[A_ROWS];
    for (int i = 0; i < A_ROWS; i++) {
      aIds[i] = (long) i;
    }
    builder.column("A", "id", aIds);
    Object[] ids = new Object[B_ROWS];
    Object[] names = new Object[B_ROWS];
    Object[] scores = new Object[B_ROWS];
    Object[] tags = new Object[B_ROWS];
    for (int j = 0; j < B_ROWS; j++) {
      List<Object> b = bProperties(j);
      ids[j] = b.get(0);
      names[j] = b.get(1);
      scores[j] = b.get(2);
      tags[j] = b.get(3);
    }
    builder
        .column("B", "id", ids)
        .column("B", "name", names)
        .column("B", "score", scores)
        .column("B", "tags", tags);
    // Every A points to B (a % 37); every third A also to B (40 + a % 5). B 37..39 and 45..49
    // have no incoming edge.
    for (int a = 0; a < A_ROWS; a++) {
      addTo(builder, a, a % 37);
      if (a % 3 == 0) {
        addTo(builder, a, 40 + a % 5);
      }
    }
    fanInTables = builder.build();
    fanIn = InMemoryStorage.of(fanInTables);
  }

  private static void addTo(InMemoryTables.Builder builder, int a, int b) {
    int k = TO_EDGES.size();
    TO_EDGES.add(new long[] {a, b});
    builder.edge("TO", a, b, toProperties(k).get(0), toProperties(k).get(1));
  }

  /** B row {@code j}: id, name, score, tags with nulls and an empty list. */
  private static List<Object> bProperties(int j) {
    return java.util.Arrays.asList(
        1000L + j,
        j % 6 == 2 ? null : "b" + j,
        j % 5 == 1 ? null : j * 3,
        j % 7 == 3
            ? null
            : j % 11 == 0
                ? NestedTestValues.list()
                : NestedTestValues.list("t" + j, j % 2 == 0 ? null : "x"));
  }

  /** TO edge {@code k}: w (INT32) and note (STRING), with nulls. */
  private static List<Object> toProperties(int k) {
    return java.util.Arrays.asList(k % 9 == 4 ? null : k % 13, k % 4 == 1 ? null : "e" + k);
  }

  private static NestedTestValues.Struct b(int j) {
    List<Object> fields = new ArrayList<>();
    fields.add(new InternalId(1, j));
    fields.add("B");
    fields.addAll(bProperties(j));
    return new NestedTestValues.Struct(fields);
  }

  @AfterAll
  static void closeTables() {
    tables.close();
    fanInTables.close();
    floatTables.close();
  }

  private static List<List<Object>> run(String query) {
    return InMemoryQueries.execute(storage, InMemoryStatistics.of(storage), query);
  }

  private static List<List<Object>> run(String query, int threads) {
    return InMemoryQueries.execute(
        storage,
        InMemoryQueries.map(storage, InMemoryStatistics.of(storage), query),
        ExecutionOptions.withThreads(threads));
  }

  private static NestedTestValues.Struct p(int i) {
    return NestedTestValues.struct(
        new InternalId(0, i),
        "P",
        (long) i,
        i % 7 == 3 ? null : "p" + i,
        i % 5 == 1 ? null : i % 11);
  }

  @Test
  void singleLabelNodeValuesCrossBatches() {
    List<List<Object>> rows = new ArrayList<>(run("MATCH (n:P) RETURN n"));
    assertEquals(P_ROWS, rows.size());
    rows.sort(
        Comparator.comparingLong(row -> ((InternalId) fields(row.getFirst()).get(0)).offset()));
    for (int i = 0; i < P_ROWS; i++) {
      assertEquals(List.of(p(i)), rows.get(i), "row " + i);
    }
  }

  @Test
  void multiLabelValuesHaveNullsForTheOtherTablesProperties() {
    List<List<Object>> rows = run("MATCH (n:Q:P) WHERE n.id >= 2499 RETURN n");
    List<Object> values = new ArrayList<>();
    for (List<Object> row : rows) {
      values.add(row.getFirst());
    }
    // Fields: _ID, _LABEL, id, name, score, born.
    assertTrue(
        values.contains(
            NestedTestValues.struct(new InternalId(0, 2499), "P", 2499L, "p2499", 2499 % 11, null)),
        values.toString());
    assertTrue(
        values.contains(NestedTestValues.struct(new InternalId(1, 0), "Q", 5000L, "q0", null, 10)),
        values.toString());
    assertTrue(
        values.contains(
            NestedTestValues.struct(new InternalId(1, 1), "Q", 5001L, null, null, null)),
        values.toString());
    assertEquals(3, values.size());
  }

  @Test
  void relationshipValuesUseTheStoredDirection() {
    List<List<Object>> forward = run("MATCH (a:P)-[r:KNOWS]->(b:P) WHERE a.id = 3 RETURN r");
    List<List<Object>> backward = run("MATCH (b:P)<-[r:KNOWS]-(a:P) WHERE a.id = 3 RETURN r");
    NestedTestValues.Struct expected =
        NestedTestValues.struct(
            new InternalId(0, 3), new InternalId(0, 1), "KNOWS", new InternalId(2, 2), 7L);
    assertEquals(List.of(List.of(expected)), forward);
    assertEquals(List.of(List.of(expected)), backward);
  }

  @Test
  void relationshipLabelsOfSeveralGroups() {
    List<List<Object>> rows = new ArrayList<>(run("MATCH (a:P)-[r]->(b) WHERE a.id < 3 RETURN r"));
    rows.sort(Comparator.comparing(Object::toString));
    assertEquals(
        List.of(
            List.of(
                NestedTestValues.struct(
                    new InternalId(0, 0),
                    new InternalId(0, 1),
                    "KNOWS",
                    new InternalId(2, 0),
                    5L,
                    null)),
            List.of(
                NestedTestValues.struct(
                    new InternalId(0, 0),
                    new InternalId(0, 2),
                    "KNOWS",
                    new InternalId(2, 1),
                    null,
                    null)),
            List.of(
                NestedTestValues.struct(
                    new InternalId(0, 1),
                    new InternalId(1, 0),
                    "LIKES",
                    new InternalId(4, 0),
                    9L,
                    null)),
            List.of(
                NestedTestValues.struct(
                    new InternalId(0, 2),
                    new InternalId(1, 1),
                    "LIKES",
                    new InternalId(4, 1),
                    null,
                    null))),
        rows);
  }

  /** KNOWS stores w and SEES stores note: each group's rows read the other's property as null. */
  @Test
  void relationshipGroupsWithDifferentPropertiesReadNullsForTheOthers() {
    List<List<Object>> rows =
        new ArrayList<>(run("MATCH (a:P)-[r:KNOWS|SEES]->(b) WHERE a.id > 2 RETURN r"));
    rows.sort(Comparator.comparing(Object::toString));
    // Fields: _SRC, _DST, _LABEL, _ID, w, note. SEES is group 5 with table 6.
    assertEquals(
        List.of(
            List.of(
                NestedTestValues.struct(
                    new InternalId(0, 3),
                    new InternalId(0, 1),
                    "KNOWS",
                    new InternalId(2, 2),
                    7L,
                    null)),
            List.of(
                NestedTestValues.struct(
                    new InternalId(0, 4),
                    new InternalId(1, 1),
                    "SEES",
                    new InternalId(6, 0),
                    null,
                    "n4"))),
        rows);
  }

  /**
   * Binder scenario "Distinct and grouped values": every distinct value appears once with its
   * complete value, and the grouped counts equal those of {@code RETURN id(b), count(*)} on the
   * same data, with one and several workers.
   */
  @Test
  void distinctAndGroupedValuesKeyOnTheInternalId() {
    List<List<Object>> distinct =
        new ArrayList<>(run("MATCH (a:P)-[:KNOWS]->(b:P) RETURN DISTINCT b"));
    distinct.sort(Comparator.comparing(Object::toString));
    assertEquals(List.of(List.of(p(1)), List.of(p(2))), distinct);
    assertGroupedCountsMatchTheIdCounts(storage, "MATCH (a:P)-[:KNOWS]->(b:P) RETURN ");

    List<List<Object>> fanInDistinct =
        InMemoryQueries.execute(
            fanIn, InMemoryStatistics.of(fanIn), "MATCH (a:A)-[:TO]->(b:B) RETURN DISTINCT b");
    Map<InternalId, Object> seen = new HashMap<>();
    for (List<Object> row : fanInDistinct) {
      InternalId id = (InternalId) fields(row.getFirst()).get(0);
      assertEquals(null, seen.put(id, row.getFirst()), "duplicate " + id);
      assertEquals(b((int) id.offset()), row.getFirst());
    }
    assertEquals(37 + 5, seen.size());
    assertGroupedCountsMatchTheIdCounts(fanIn, "MATCH (a:A)-[:TO]->(b:B) RETURN ");
  }

  private static void assertGroupedCountsMatchTheIdCounts(InMemoryStorage on, String prefix) {
    Map<InternalId, Long> idCounts = new TreeMap<>(Comparator.comparing(InternalId::toString));
    for (List<Object> row : execute(on, prefix + "id(b), count(*)", 1, 0)) {
      assertEquals(null, idCounts.put((InternalId) row.get(0), (Long) row.get(1)), row.toString());
    }
    assertTrue(idCounts.size() > 1, prefix + ": too few groups " + idCounts);
    for (int threads : new int[] {1, 4}) {
      Map<InternalId, Long> valueCounts = new TreeMap<>(Comparator.comparing(InternalId::toString));
      for (List<Object> row : execute(on, prefix + "b, count(*)", threads, 0)) {
        InternalId id = (InternalId) fields(row.get(0)).get(0);
        assertEquals(null, valueCounts.put(id, (Long) row.get(1)), row.toString());
      }
      assertEquals(idCounts, valueCounts, prefix + threads + " threads");
    }
  }

  private static List<List<Object>> execute(
      InMemoryStorage on, String query, int threads, int partitionBits) {
    return InMemoryQueries.execute(
        on,
        InMemoryQueries.map(on, InMemoryStatistics.of(on), query),
        ExecutionOptions.withThreads(threads).withHashPartitionBits(partitionBits));
  }

  /**
   * Hash-aggregate scenario "Payload values per group": node values with INT32, STRING and LIST
   * properties and nulls, about 160 input rows per group, grouped with several workers and
   * partitions; each group's value is the node's stored value and the result equals the
   * single-worker result.
   */
  @Test
  void groupedPayloadsAreIndependentOfWorkersAndPartitions() {
    String query = "MATCH (a:A)-[:TO]->(b:B) RETURN b, count(*)";
    long[] counts = new long[B_ROWS];
    for (long[] edge : TO_EDGES) {
      counts[(int) edge[1]]++;
    }
    List<List<Object>> expected = new ArrayList<>();
    for (int j = 0; j < B_ROWS; j++) {
      if (counts[j] > 0) {
        expected.add(List.of(b(j), counts[j]));
      }
    }
    List<List<Object>> singleWorker = sortedByFirstId(execute(fanIn, query, 1, 0));
    assertEquals(expected, singleWorker, "single worker");
    for (int threads : new int[] {1, 3}) {
      for (int bits : new int[] {0, 4}) {
        List<List<Object>> rows = sortedByFirstId(execute(fanIn, query, threads, bits));
        assertEquals(singleWorker, rows, threads + " threads, " + bits + " partition bits");
      }
    }
  }

  /**
   * Hash-aggregate requirement "Graph value payloads": DOUBLE and FLOAT leaves of node and
   * relationship values, with nulls, read back through grouping and DISTINCT as stored.
   */
  @Test
  void doubleAndFloatPayloadLeavesReadBackThroughGroupingAndDistinct() {
    long[] counts = new long[M_ROWS];
    for (long[] edge : R_EDGES) {
      counts[(int) edge[1]]++;
    }
    List<List<Object>> grouped = new ArrayList<>();
    List<List<Object>> distinct = new ArrayList<>();
    for (int j = 0; j < M_ROWS; j++) {
      if (counts[j] > 0) {
        grouped.add(List.of(m(j), counts[j]));
        distinct.add(List.of(m(j)));
      }
    }
    assertEquals(M_ROWS - 4, grouped.size());
    String match = "MATCH (s:S)-[r:R]->(m:M) ";
    assertEquals(grouped, sortedById(execute(floats, match + "RETURN m, count(*)", 1, 0), 0));
    assertEquals(distinct, sortedById(execute(floats, match + "RETURN DISTINCT m", 1, 0), 0));

    List<List<Object>> relationships = new ArrayList<>();
    for (int k = 0; k < R_EDGES.size(); k++) {
      if (R_EDGES.get(k)[0] < 40) {
        relationships.add(List.of(r(k)));
      }
    }
    assertEquals(
        relationships,
        sortedById(execute(floats, match + "WHERE s.id < 40 RETURN DISTINCT r", 1, 0), 3));
  }

  /**
   * Hash-aggregate requirement "Graph value payloads": grouping and DISTINCT over node and
   * relationship values give the single-worker result with one and three workers, one and sixteen
   * partitions, and the default and the smallest aggregation directory. The smallest directory
   * resets many times while the payloads are stored; the test checks that resets happened.
   */
  @Test
  void payloadsAreIndependentOfWorkersPartitionsAndResets() {
    long[] bCounts = new long[B_ROWS];
    for (long[] edge : TO_EDGES) {
      bCounts[(int) edge[1]]++;
    }
    List<List<Object>> bGrouped = new ArrayList<>();
    List<List<Object>> bDistinct = new ArrayList<>();
    for (int j = 0; j < B_ROWS; j++) {
      if (bCounts[j] > 0) {
        bGrouped.add(List.of(b(j), bCounts[j]));
        bDistinct.add(List.of(b(j)));
      }
    }
    String to = "MATCH (a:A)-[r:TO]->(b:B) ";
    assertPayloadSweep(fanIn, to + "RETURN b, count(*)", 0, bGrouped);
    assertPayloadSweep(fanIn, to + "RETURN DISTINCT b", 0, bDistinct);

    long[] mCounts = new long[M_ROWS];
    for (long[] edge : R_EDGES) {
      mCounts[(int) edge[1]]++;
    }
    List<List<Object>> mDistinct = new ArrayList<>();
    for (int j = 0; j < M_ROWS; j++) {
      if (mCounts[j] > 0) {
        mDistinct.add(List.of(m(j)));
      }
    }
    List<List<Object>> rDistinct = new ArrayList<>();
    for (int k = 0; k < R_EDGES.size(); k++) {
      rDistinct.add(List.of(r(k)));
    }
    String r = "MATCH (s:S)-[r:R]->(m:M) ";
    assertPayloadSweep(floats, r + "RETURN DISTINCT m", 0, mDistinct);
    assertPayloadSweep(floats, r + "RETURN DISTINCT r", 3, rDistinct);
  }

  /**
   * Runs {@code query} over {@code threads x partition bits x directory slots} and checks every
   * result, sorted by the {@code _ID} at field {@code idField} of the first column, against {@code
   * expected}; the smallest directory must have reset.
   */
  private static void assertPayloadSweep(
      InMemoryStorage on, String query, int idField, List<List<Object>> expected) {
    PhysicalPlan plan = InMemoryQueries.map(on, InMemoryStatistics.of(on), query);
    for (int threads : new int[] {1, 3}) {
      for (int bits : new int[] {0, 4}) {
        for (int slots :
            new int[] {
              ExecutionOptions.DEFAULT_AGGREGATE_DIRECTORY_SLOTS,
              ExecutionOptions.MIN_AGGREGATE_DIRECTORY_SLOTS
            }) {
          ExecutionOptions options =
              ExecutionOptions.withThreads(threads)
                  .withHashPartitionBits(bits)
                  .withAggregateDirectorySlots(slots);
          String label =
              query + ": " + threads + " threads, " + bits + " partition bits, " + slots + " slots";
          long[] resets = new long[1];
          List<List<Object>> rows = executeProfiled(on, plan, options, resets);
          assertEquals(expected, sortedById(rows, idField), label);
          if (slots == ExecutionOptions.MIN_AGGREGATE_DIRECTORY_SLOTS) {
            assertTrue(resets[0] > 0, label + ": no directory reset");
          }
        }
      }
    }
  }

  /**
   * As {@link InMemoryQueries#execute}, also storing the plan's aggregation resets in {@code
   * resets}.
   */
  private static List<List<Object>> executeProfiled(
      InMemoryStorage on, PhysicalPlan plan, ExecutionOptions options, long[] resets) {
    MemoryGovernor governor = new MemoryGovernor(1L << 30, new MemoryMetrics());
    try (TaskScheduler scheduler = TaskScheduler.create(options.maxThreads());
        Transaction transaction = on.transaction()) {
      MemoryScope scope = MemoryScope.create("graph payload sweep", ScopeRole.QUERY);
      ExecutionContext context = ExecutionContext.create(transaction, governor, scope, options);
      ResultBatches.Drained table;
      try {
        table = ResultBatches.execute(scheduler, plan, context);
      } finally {
        scope.close();
      }
      try (table) {
        resets[0] = table.stream().profile().total(QueryProfile.Metric.AGGREGATE_RESETS);
        return PipelineFixture.rows(table);
      }
    } finally {
      governor.close();
    }
  }

  /** {@code rows} sorted by the {@code _ID} at field {@code idField} of their first value. */
  private static List<List<Object>> sortedById(List<List<Object>> rows, int idField) {
    List<List<Object>> sorted = new ArrayList<>(rows);
    sorted.sort(
        Comparator.comparingLong(
            row -> ((InternalId) fields(row.getFirst()).get(idField)).offset()));
    return sorted;
  }

  private static List<List<Object>> sortedByFirstId(List<List<Object>> rows) {
    List<List<Object>> sorted = new ArrayList<>(rows);
    sorted.sort(
        Comparator.comparingLong(row -> ((InternalId) fields(row.getFirst()).get(0)).offset()));
    return sorted;
  }

  /**
   * Binds, plans, optimizes and maps {@code query} as {@link InMemoryQueries#map} does, but over
   * {@code view}, so a test can interpose on the tables an execution reads.
   */
  private static PhysicalPlan mapOver(InMemoryStorage on, StorageView view, String query) {
    return mapOver(on, view, query, true);
  }

  /** {@link #mapOver}, with the path-property probes' path masks removed unless {@code masks}. */
  private static PhysicalPlan mapOver(
      InMemoryStorage on, StorageView view, String query, boolean masks) {
    BoundStatement bound =
        Binder.bind(
            Parser.parseQuery(query).getFirst(),
            on.catalog(),
            FunctionRegistry.builtIn(),
            TestConstants.evaluator());
    PlannerStatistics statistics = InMemoryStatistics.of(on);
    LogicalPlan optimized =
        Optimizer.optimize(
                bound, Planner.plan(bound), Optional.of(statistics), statistics.snapshotId())
            .plan();
    if (!masks) {
      optimized =
          new LogicalPlan(
              PlanRewrites.transformUp(
                  optimized.root(),
                  operator ->
                      operator instanceof LogicalOperator.PathPropertyProbe probe
                          ? probe.withPathMaskTables(List.of())
                          : operator),
              optimized.result());
    }
    return PhysicalMapper.map(optimized, view);
  }

  /** {@code storage}'s view with every node table scan reporting each batch to {@code onBatch}. */
  private static StorageView observedView(Runnable onBatch) {
    StorageView view = storage.view();
    Map<Long, NodeTableSource> observed = new HashMap<>();
    for (Map.Entry<Long, NodeTableSource> table : view.nodeTables().entrySet()) {
      observed.put(table.getKey(), new ObservedNodeTable(table.getValue(), onBatch));
    }
    return new StorageView(view.catalog(), observed, view.relTables());
  }

  /** The pipeline whose sink is the hash aggregate: the build of a grouped query. */
  private static int buildPipeline(PhysicalPlan plan) {
    for (Pipeline pipeline : plan.pipelines()) {
      if (pipeline.sink().type() == PhysicalOperatorType.AGGREGATE) {
        return pipeline.id();
      }
    }
    throw new AssertionError("no aggregate build pipeline");
  }

  /** Executes {@code plan} under {@code governor} with {@code threads} workers. */
  private static void executeUnder(
      PhysicalPlan plan,
      MemoryGovernor governor,
      int threads,
      AtomicReference<ExecutionContext> published) {
    try (TaskScheduler scheduler = TaskScheduler.create(threads);
        Transaction transaction = storage.transaction()) {
      MemoryScope scope = MemoryScope.create("graph payload cleanup", ScopeRole.QUERY);
      ExecutionContext context =
          ExecutionContext.create(
              transaction,
              governor,
              scope,
              // One morsel per worker, so two threads fan the small build out to two workers. Pins
              // the default capacity: the denying limits are sized for its batches.
              ExecutionOptions.withThreads(threads)
                  .withRowsPerWorker(1)
                  .withVectorCapacity(Limits.DEFAULT_VECTOR_CAPACITY));
      published.set(context);
      try {
        ResultBatches.execute(scheduler, plan, context).close();
      } finally {
        scope.close();
      }
    }
  }

  /**
   * Hash-aggregate scenario "Payload cleanup": the query is cancelled from the build's scan once
   * the first batch has been aggregated (payload bytes are held at that moment), and a memory limit
   * denies the build pipeline; both fail in the build pipeline and leave no governed bytes.
   */
  @Test
  void payloadBuffersAreReleasedWhenTheBuildIsCancelledOrDenied() {
    String query = "MATCH (n:P) RETURN n, count(*)";
    for (int threads : new int[] {1, 2}) {
      MemoryGovernor governor = new MemoryGovernor(1L << 30, new MemoryMetrics());
      AtomicReference<ExecutionContext> context = new AtomicReference<>();
      AtomicInteger batches = new AtomicInteger();
      AtomicLong heldAtCancel = new AtomicLong(-1);
      PhysicalPlan plan =
          mapOver(
              storage,
              observedView(
                  () -> {
                    // Called on entry to a scan step: the second step starts after the first
                    // batch went through the aggregate on a single worker.
                    if (batches.incrementAndGet() == 2) {
                      heldAtCancel.set(governor.outstandingBytes());
                      context.get().cancel();
                    }
                  }),
              query);
      try {
        QueryExecutionException cancelled =
            org.junit.jupiter.api.Assertions.assertThrows(
                QueryExecutionException.class,
                () -> executeUnder(plan, governor, threads, context));
        assertEquals(QueryExecutionException.CANCELLED, cancelled.diagnosticId(), threads + "");
        assertEquals(buildPipeline(plan), cancelled.pipelineId(), threads + " threads");
        assertTrue(heldAtCancel.get() > 0, threads + " threads: nothing held at cancellation");
        assertEquals(0, governor.outstandingBytes(), threads + ": cancelled build left bytes");
      } finally {
        governor.close();
      }
    }
    // Every denial is in the build pipeline; 256 KiB denies its setup, 512 KiB and 1 MiB deny it
    // after it aggregated a batch, and 2 MiB suffices.
    int deniedMidBuild = 0;
    for (long limit : new long[] {1L << 18, 1L << 19, 1L << 20, 1L << 21}) {
      MemoryGovernor governor = new MemoryGovernor(limit, new MemoryMetrics());
      AtomicInteger batches = new AtomicInteger();
      PhysicalPlan plan = mapOver(storage, observedView(batches::incrementAndGet), query);
      try {
        executeUnder(plan, governor, 2, new AtomicReference<>());
      } catch (QueryExecutionException failure) {
        assertEquals(QueryExecutionException.MEMORY_LIMIT, failure.diagnosticId(), limit + "");
        assertEquals(buildPipeline(plan), failure.pipelineId(), limit + ": denied outside build");
        if (batches.get() > 1) {
          deniedMidBuild++;
        }
      } finally {
        assertEquals(0, governor.outstandingBytes(), limit + ": failed build left bytes behind");
        governor.close();
      }
    }
    assertTrue(deniedMidBuild > 0, "no limit denied the build after it aggregated a batch");
  }

  /**
   * The pipelines whose sinks are a path-property probe's build sides: hash-join builds keyed by an
   * unnamed intermediate node's or relationship's {@code _ID}.
   */
  private static Set<Integer> pathBuildPipelines(PhysicalPlan plan) {
    Set<Integer> result = new HashSet<>();
    for (Pipeline pipeline : plan.pipelines()) {
      if (pipeline.sink().type() == PhysicalOperatorType.HASH_JOIN_BUILD
          && pipeline.sink().describe().startsWith("keys=[._ID]")) {
        result.add(pipeline.id());
      }
    }
    return result;
  }

  /**
   * Scenario "Cancellation during probe": a path value query is cancelled at every scan batch in
   * turn, which covers the node and relationship build sides of its path-property probe, and denied
   * by a sweep of memory limits; with 1 and 3 workers every failure leaves no governed bytes,
   * owners or leases, and some cancellation and some denial land in a build side.
   */
  @Test
  void pathPropertyProbeBuildsReleaseEverythingWhenCancelledOrDenied() {
    String query = "MATCH (a:P)-[e:KNOWS*1..2]->(b:P) RETURN e";
    for (int threads : new int[] {1, 3}) {
      Set<Integer> buildCancels = new HashSet<>();
      Set<Integer> builds = null;
      for (int cancelAt = 1; cancelAt <= 40; cancelAt++) {
        MemoryGovernor governor = new MemoryGovernor(1L << 30, new MemoryMetrics());
        AtomicReference<ExecutionContext> context = new AtomicReference<>();
        AtomicInteger batches = new AtomicInteger();
        int target = cancelAt;
        PhysicalPlan plan =
            mapOver(
                storage,
                observedView(
                    () -> {
                      if (batches.incrementAndGet() == target) {
                        context.get().cancel();
                      }
                    }),
                query);
        builds = pathBuildPipelines(plan);
        try {
          executeUnder(plan, governor, threads, context);
        } catch (QueryExecutionException cancelled) {
          assertEquals(QueryExecutionException.CANCELLED, cancelled.diagnosticId(), threads + "");
          if (builds.contains(cancelled.pipelineId())) {
            buildCancels.add(cancelled.pipelineId());
          }
        } finally {
          assertReleased(governor, threads + " threads at " + cancelAt);
        }
      }
      assertEquals(2, builds.size(), "node and relationship build sides");
      assertEquals(builds, buildCancels, threads + " threads: cancelled in each build side");
    }
    // Path masks run the extend first and shrink the builds, so no limit of the sweep lands in a
    // masked build; the unmasked plan's full builds keep the denial inside a build side covered.
    for (boolean masks : new boolean[] {true, false}) {
      for (int threads : new int[] {1, 3}) {
        int deniedInBuild = 0;
        for (long limit = 1L << 16; limit <= 1L << 23; limit <<= 1) {
          MemoryGovernor governor = new MemoryGovernor(limit, new MemoryMetrics());
          PhysicalPlan plan = mapOver(storage, storage.view(), query, masks);
          try {
            executeUnder(plan, governor, threads, new AtomicReference<>());
          } catch (QueryExecutionException failure) {
            assertEquals(QueryExecutionException.MEMORY_LIMIT, failure.diagnosticId(), limit + "");
            if (pathBuildPipelines(plan).contains(failure.pipelineId())) {
              deniedInBuild++;
            }
          } finally {
            assertReleased(governor, threads + " threads, limit " + limit + ", masks " + masks);
          }
        }
        assertTrue(
            masks || deniedInBuild > 0, threads + " threads: no limit denied a path build side");
      }
    }
  }

  /** Governed bytes, owners and leases are back at baseline; closes {@code governor}. */
  private static void assertReleased(MemoryGovernor governor, String what) {
    assertEquals(0, governor.outstandingBytes(), what + ": native bytes at baseline");
    MemoryMetrics.Snapshot snapshot = governor.metrics().snapshot();
    assertEquals(0, snapshot.ownersOutstanding(), what + ": owners released");
    assertEquals(0, snapshot.leasesOutstanding(), what + ": leases released");
    governor.close();
  }

  /** Path values are the same whatever the worker count. */
  @Test
  void pathValuesAreIndependentOfTheWorkerCount() {
    String query =
        "MATCH p = (a:P)-[:KNOWS*1..2]->(b:P) RETURN a.id, b.id, p, rels(p), is_trail(p)";
    List<List<Object>> one = null;
    for (int threads : new int[] {1, 3}) {
      List<List<Object>> rows =
          new ArrayList<>(
              InMemoryQueries.execute(
                  storage,
                  InMemoryQueries.map(storage, InMemoryStatistics.of(storage), query),
                  ExecutionOptions.withThreads(threads)));
      rows.sort(java.util.Comparator.comparing(Object::toString));
      if (one == null) {
        one = rows;
        assertTrue(!rows.isEmpty(), "the graph has paths");
      } else {
        assertEquals(one, rows, threads + " threads");
      }
    }
  }

  /** A node table whose scans call {@code onBatch} on entry to every {@code next}. */
  private record ObservedNodeTable(NodeTableSource table, Runnable onBatch)
      implements NodeTableSource {

    @Override
    public String tableName() {
      return table.tableName();
    }

    @Override
    public long tableId() {
      return table.tableId();
    }

    @Override
    public int columnCount() {
      return table.columnCount();
    }

    @Override
    public String columnName(int columnId) {
      return table.columnName(columnId);
    }

    @Override
    public LogicalTypeFrame columnType(int columnId) {
      return table.columnType(columnId);
    }

    @Override
    public List<VectorLayout> scanVectorLayouts(int[] columnIds) {
      return table.scanVectorLayouts(columnIds);
    }

    @Override
    public long cardinality() {
      return table.cardinality();
    }

    @Override
    public int numNodeGroups() {
      return table.numNodeGroups();
    }

    @Override
    public long numRowsInNodeGroup(int groupIndex) {
      return table.numRowsInNodeGroup(groupIndex);
    }

    @Override
    public boolean isVisible(long offset) {
      return table.isVisible(offset);
    }

    @Override
    public int primaryKeyColumnId() {
      return table.primaryKeyColumnId();
    }

    @Override
    public IndexDescriptor indexDescriptor(String name) {
      return table.indexDescriptor(name);
    }

    @Override
    public IndexProbeContext newIndexReadContext(ProviderMemory memory) {
      return table.newIndexReadContext(memory);
    }

    @Override
    public long lookupPrimaryKey(ValueVector keys, int position, IndexProbeContext context) {
      return table.lookupPrimaryKey(keys, position, context);
    }

    @Override
    public NodeTableScan scan(
        ReadSnapshot snapshot,
        List<Integer> columnIds,
        Map<Integer, ColumnPredicateSet> predicates,
        NodeOffsetMask semiMask,
        ScanRowFilter rowFilter,
        ProviderMemory memory) {
      NodeTableScan scan = table.scan(snapshot, columnIds, predicates, semiMask, rowFilter, memory);
      return new NodeTableScan() {
        @Override
        public List<VectorLayout> vectorLayouts() {
          return scan.vectorLayouts();
        }

        @Override
        public ScanMetrics metrics() {
          return scan.metrics();
        }

        @Override
        public void openRange(long startOffset, long endOffset, int slice, int sliceCount) {
          scan.openRange(startOffset, endOffset, slice, sliceCount);
        }

        @Override
        public boolean next(DataChunk output) {
          onBatch.run();
          return scan.next(output);
        }

        @Override
        public boolean lookup(long offset, DataChunk output) {
          return scan.lookup(offset, output);
        }

        @Override
        public void close() {
          scan.close();
        }
      };
    }
  }

  /**
   * Node and relationship values in the interpreted, eager and adaptive tiers equal the row
   * reference evaluator's values: single-label node values after filters that leave all, sparse and
   * dense selections; multi-label node values, whose {@code _LABEL} is the internal {@code
   * LABEL(_ID, list)} function; and relationship values after an extension from a flat bound node,
   * with and without filters on the relationship.
   */
  @Test
  void everyTierAgreesWithTheRowReferenceEvaluator() {
    for (String filter :
        List.of("", "WHERE n.name CONTAINS '7' ", "WHERE n.id > 5 AND n.id <> 300 ")) {
      String query = "MATCH (n:P) " + filter + "RETURN n";
      BoundExpression.NodeExpression node =
          (BoundExpression.NodeExpression) projected(storage, query);
      Map<InternalId, Object> expected = new HashMap<>();
      for (int i = 0; i < P_ROWS; i++) {
        List<Object> values = pProperties(i);
        if (keeps(filter, (Long) values.get(0), (String) values.get(1))) {
          expectNode(expected, node, new InternalId(0, i), List.of("id", "name", "score"), values);
        }
      }
      assertEveryTier(storage, query, 0, expected);
    }
  }

  @Test
  void everyTierAgreesWithTheRowReferenceEvaluatorOnMultiLabelValues() {
    for (String filter : List.of("", "WHERE n.name CONTAINS '7' ", "WHERE n.id > 5 ")) {
      String query = "MATCH (n:P:Q) " + filter + "RETURN n";
      BoundExpression.NodeExpression node =
          (BoundExpression.NodeExpression) projected(storage, query);
      assertTrue(
          node.label() instanceof BoundExpression.ScalarFunctionExpression,
          "multi-label _LABEL is the LABEL function: " + node.label());
      Map<InternalId, Object> expected = new HashMap<>();
      List<String> names = List.of("id", "name", "score", "born");
      for (int i = 0; i < P_ROWS; i++) {
        List<Object> values = new ArrayList<>(pProperties(i));
        values.add(null);
        if (keeps(filter, (Long) values.get(0), (String) values.get(1))) {
          expectNode(expected, node, new InternalId(0, i), names, values);
        }
      }
      List<List<Object>> q =
          List.of(
              java.util.Arrays.asList(5000L, "q0", null, new RowReferenceEvaluator.Date(10)),
              java.util.Arrays.asList(5001L, null, null, null));
      for (int j = 0; j < q.size(); j++) {
        if (keeps(filter, (Long) q.get(j).get(0), (String) q.get(j).get(1))) {
          expectNode(expected, node, new InternalId(1, j), names, q.get(j));
        }
      }
      assertEveryTier(storage, query, 0, expected);
    }
  }

  @Test
  void everyTierAgreesWithTheRowReferenceEvaluatorOnRelationshipValues() {
    for (String filter : List.of("", "WHERE r.note CONTAINS '7' ", "WHERE a.id = 42 ")) {
      String query = "MATCH (a:A)-[r:TO]->(b:B) " + filter + "RETURN r";
      BoundExpression.RelExpression rel = (BoundExpression.RelExpression) projected(fanIn, query);
      Map<InternalId, Object> expected = new HashMap<>();
      for (int k = 0; k < TO_EDGES.size(); k++) {
        long[] edge = TO_EDGES.get(k);
        List<Object> values = toProperties(k);
        boolean keep =
            switch (filter) {
              case "" -> true;
              case "WHERE r.note CONTAINS '7' " ->
                  values.get(1) != null && ((String) values.get(1)).contains("7");
              default -> edge[0] == 42;
            };
        if (!keep) {
          continue;
        }
        Map<String, Object> row = new HashMap<>();
        row.put(rel.srcNodeName() + "._ID", new InternalId(0, edge[0]));
        row.put(rel.dstNodeName() + "._ID", new InternalId(1, edge[1]));
        row.put(rel.internalId().uniqueName(), new InternalId(2, k));
        List<String> names = List.of("w", "note");
        for (BoundExpression.PropertyExpression property : rel.properties()) {
          int at = names.indexOf(property.propertyName());
          if (at >= 0) {
            row.put(property.uniqueName(), RowReferenceEvaluator.of(values.get(at)));
          }
        }
        expected.put(new InternalId(2, k), reference(RowReferenceEvaluator.evaluate(rel, row)));
      }
      assertTrue(!expected.isEmpty(), query);
      assertEveryTier(fanIn, query, 3, expected);
    }
  }

  /**
   * Expression scenario "Label by table ID" in every tier: {@code r:KNOWS|SEES} binds tables 2 and
   * 6, while the unbound {@code LIKES} group and table (3 and 4) and group 5 sit between them, so
   * the {@code LABEL} list has empty entries between its two labels. Filters leave all rows and a
   * selection that keeps both groups.
   */
  @Test
  void everyTierAgreesWithTheRowReferenceEvaluatorOnAGappedLabelList() {
    // KNOWS edges (table 2) and the SEES edge (table 6): source, destination, w, note.
    List<List<Object>> edges =
        List.of(
            java.util.Arrays.asList(new InternalId(0, 0), new InternalId(0, 1), 5L, null),
            java.util.Arrays.asList(new InternalId(0, 0), new InternalId(0, 2), null, null),
            java.util.Arrays.asList(new InternalId(0, 3), new InternalId(0, 1), 7L, null),
            java.util.Arrays.asList(new InternalId(0, 4), new InternalId(1, 1), null, "n4"));
    List<InternalId> relIds =
        List.of(
            new InternalId(2, 0), new InternalId(2, 1), new InternalId(2, 2), new InternalId(6, 0));
    for (String filter : List.of("", "WHERE a.id > 0 ")) {
      String query = "MATCH (a:P)-[r:KNOWS|SEES]->(b) " + filter + "RETURN r";
      BoundExpression.RelExpression rel = (BoundExpression.RelExpression) projected(storage, query);
      BoundExpression.ScalarFunctionExpression label =
          (BoundExpression.ScalarFunctionExpression) rel.label();
      List<String> labels = new ArrayList<>();
      for (var text :
          ((BoundValue.StringListValue)
                  ((BoundExpression.LiteralExpression) label.children().get(1)).value())
              .values()) {
        labels.add(new String(text.copyBytes(), java.nio.charset.StandardCharsets.UTF_8));
      }
      assertEquals(List.of("", "", "KNOWS", "", "", "", "SEES"), labels, "gapped label list");
      Map<InternalId, Object> expected = new HashMap<>();
      for (int k = 0; k < edges.size(); k++) {
        List<Object> edge = edges.get(k);
        if (!filter.isEmpty() && ((InternalId) edge.get(0)).offset() == 0) {
          continue;
        }
        Map<String, Object> row = new HashMap<>();
        row.put(rel.srcNodeName() + "._ID", edge.get(0));
        row.put(rel.dstNodeName() + "._ID", edge.get(1));
        row.put(rel.internalId().uniqueName(), relIds.get(k));
        List<String> names = List.of("w", "note");
        for (BoundExpression.PropertyExpression property : rel.properties()) {
          int at = names.indexOf(property.propertyName());
          if (at >= 0) {
            row.put(property.uniqueName(), RowReferenceEvaluator.of(edge.get(2 + at)));
          }
        }
        expected.put(relIds.get(k), reference(RowReferenceEvaluator.evaluate(rel, row)));
      }
      assertTrue(
          expected.values().toString().contains("KNOWS")
              && expected.values().toString().contains("SEES"),
          query + ": both labels expected " + expected);
      assertEveryTier(storage, query, 3, expected);
    }
  }

  /** P row {@code i}: id, name, score. */
  private static List<Object> pProperties(int i) {
    return java.util.Arrays.asList(
        (long) i, i % 7 == 3 ? null : "p" + i, i % 5 == 1 ? null : i % 11);
  }

  /** The first projected expression of {@code query}, as bound. */
  private static BoundExpression projected(InMemoryStorage on, String query) {
    BoundRegularQuery bound =
        (BoundRegularQuery)
            Binder.bind(
                BinderFixtures.parse(query),
                on.catalog(),
                FunctionRegistry.builtIn(),
                TestConstants.evaluator());
    return bound
        .singleQueries()
        .getFirst()
        .queryParts()
        .getFirst()
        .projectionBody()
        .projectionExpressions()
        .getFirst();
  }

  /** Adds the reference value of {@code node} over a row of {@code id} and named properties. */
  private static void expectNode(
      Map<InternalId, Object> expected,
      BoundExpression.NodeExpression node,
      InternalId id,
      List<String> names,
      List<Object> values) {
    Map<String, Object> row = new HashMap<>();
    row.put(node.internalId().uniqueName(), id);
    for (BoundExpression.PropertyExpression property : node.properties()) {
      int at = names.indexOf(property.propertyName());
      if (at < 0) {
        throw new AssertionError("unexpected property " + property.propertyName());
      }
      row.put(property.uniqueName(), RowReferenceEvaluator.of(values.get(at)));
    }
    expected.put(id, reference(RowReferenceEvaluator.evaluate(node, row)));
  }

  /**
   * Executes {@code query}, whose only column is a value with {@code _ID} at field {@code idField},
   * in every tier and checks each row against the reference value of its {@code _ID}.
   */
  private static void assertEveryTier(
      InMemoryStorage on, String query, int idField, Map<InternalId, Object> expected) {
    PhysicalPlan plan = InMemoryQueries.map(on, InMemoryStatistics.of(on), query);
    for (CodegenOptions.Mode mode :
        List.of(
            CodegenOptions.Mode.INTERPRETED,
            CodegenOptions.Mode.EAGER,
            CodegenOptions.Mode.ADAPTIVE)) {
      List<List<Object>> rows = executeIn(on, plan, mode);
      assertEquals(expected.size(), rows.size(), mode + " " + query);
      java.util.Set<InternalId> seen = new java.util.HashSet<>();
      for (List<Object> row : rows) {
        InternalId id = (InternalId) fields(row.getFirst()).get(idField);
        assertTrue(seen.add(id), mode + " " + query + ": duplicate " + id);
        assertEquals(expected.get(id), row.getFirst(), mode + " " + query + " " + id);
      }
    }
  }

  private static boolean keeps(String filter, long id, String name) {
    if (filter.contains("CONTAINS")) {
      return name != null && name.contains("7");
    }
    if (filter.contains("<> 300")) {
      return id > 5 && id != 300;
    }
    if (filter.contains("> 5")) {
      return id > 5;
    }
    return true;
  }

  /**
   * The row reference form as executed rows hold it: strings as Java strings and dates as day
   * counts, inside values and lists.
   */
  private static Object reference(Object value) {
    if (value instanceof RowReferenceEvaluator.Str text) {
      return text.toString();
    }
    if (value instanceof RowReferenceEvaluator.Date date) {
      return date.days();
    }
    if (value instanceof NestedTestValues.Struct struct) {
      List<Object> fields = new ArrayList<>();
      for (Object field : struct.fields()) {
        fields.add(reference(field));
      }
      return new NestedTestValues.Struct(fields);
    }
    if (value instanceof List<?> list) {
      List<Object> elements = new ArrayList<>();
      for (Object element : list) {
        elements.add(reference(element));
      }
      return elements;
    }
    return value;
  }

  private static List<List<Object>> executeIn(
      InMemoryStorage on, PhysicalPlan plan, CodegenOptions.Mode mode) {
    CodegenBackend backend =
        new CodegenBackend(
            CodegenOptions.defaults()
                .withMode(mode)
                .withAdaptiveTimeBudget(java.time.Duration.ZERO));
    try {
      StatementStages stages = backend.prepare(plan);
      MemoryGovernor governor = new MemoryGovernor(1L << 30, new MemoryMetrics());
      try (TaskScheduler scheduler = TaskScheduler.create(1);
          Transaction transaction = on.transaction()) {
        MemoryScope scope = MemoryScope.create("graph tiers", ScopeRole.QUERY);
        ExecutionContext context =
            ExecutionContext.create(
                transaction,
                governor,
                scope,
                ExecutionOptions.withThreads(1),
                stages.bindingsForExecution());
        ResultBatches.Drained table;
        try {
          table = ResultBatches.execute(scheduler, plan, context);
        } finally {
          scope.close();
        }
        try (table) {
          return PipelineFixture.rows(table);
        }
      } finally {
        governor.close();
      }
    } finally {
      PipelineFixture.closeBackend(backend);
    }
  }

  @Test
  void orderByAPropertyOfAReturnedValue() {
    List<List<Object>> rows = run("MATCH (n:P) RETURN n ORDER BY n.id DESC LIMIT 3");
    assertEquals(List.of(List.of(p(2499)), List.of(p(2498)), List.of(p(2497))), rows);
  }

  @Test
  void valueNextToItsProperties() {
    List<List<Object>> rows = run("MATCH (n:P) WHERE n.id = 4 RETURN n.name, n AS m");
    assertEquals(List.of(List.of("p4", p(4))), rows);
  }

  /** Native binds {@code IS NOT NULL} over the value itself; a matched value is never null. */
  @Test
  void isNotNullOverAValue() {
    assertEquals(
        List.of(List.of((long) P_ROWS)), run("MATCH (n:P) WHERE n IS NOT NULL RETURN count(*)"));
    assertEquals(
        List.of(List.of(3L)),
        run("MATCH (a:P)-[r:KNOWS]->(b:P) WHERE r IS NOT NULL RETURN count(*)"));
    assertEquals(
        List.of(List.of(p(4))), run("MATCH (n:P) WHERE n IS NOT NULL AND n.id = 4 RETURN n"));
  }

  private static List<Object> fields(Object value) {
    return ((NestedTestValues.Struct) value).fields();
  }
}
