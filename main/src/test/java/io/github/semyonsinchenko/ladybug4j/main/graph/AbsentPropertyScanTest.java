package io.github.semyonsinchenko.ladybug4j.main.graph;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.catalog.LogicalTypeFrame;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.support.SupportEntry;
import io.github.semyonsinchenko.ladybug4j.common.support.UnsupportedFeatureException;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.main.Connection;
import io.github.semyonsinchenko.ladybug4j.main.Database;
import io.github.semyonsinchenko.ladybug4j.main.QueryResults;
import io.github.semyonsinchenko.ladybug4j.main.pipeline.PipelineFixture;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalPlan;
import io.github.semyonsinchenko.ladybug4j.planner.PlannerInvariantException;
import io.github.semyonsinchenko.ladybug4j.planner.ScanNodeTableType;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalMapper;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalPlan;
import io.github.semyonsinchenko.ladybug4j.processor.ProcessorContracts;
import io.github.semyonsinchenko.ladybug4j.processor.StorageView;
import io.github.semyonsinchenko.ladybug4j.storage.ColumnPredicateSet;
import io.github.semyonsinchenko.ladybug4j.storage.IndexDescriptor;
import io.github.semyonsinchenko.ladybug4j.storage.IndexReadContext;
import io.github.semyonsinchenko.ladybug4j.storage.NodeTableScan;
import io.github.semyonsinchenko.ladybug4j.storage.NodeTableSource;
import io.github.semyonsinchenko.ladybug4j.storage.ReadSnapshot;
import io.github.semyonsinchenko.ladybug4j.storage.RelDirection;
import io.github.semyonsinchenko.ladybug4j.storage.RelTableScan;
import io.github.semyonsinchenko.ladybug4j.storage.RelTableSource;
import io.github.semyonsinchenko.ladybug4j.storage.ScanMetrics;
import io.github.semyonsinchenko.ladybug4j.storage.ScanRowFilter;
import io.github.semyonsinchenko.ladybug4j.storage.SemiMask;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * Properties absent from some scanned tables (design I18 of change 113) over {@code
 * graph-values-db}: a multi-table node scan and a multi-table extend read a property only some
 * tables store as null for the others, including when the first scanned table lacks it and when a
 * pushed predicate names it; a single-table scan, a primary-key scan, and a primary-key lookup
 * still reject a property their one table does not store; and the scan operators fail on a real
 * per-slot layout conflict. Expected values follow the graph-values section of {@code
 * tools/generate-csr-scan-fixtures.py}.
 */
class AbsentPropertyScanTest {

  private static final Path DATABASE =
      PipelineFixture.fixture("csr-scan/graph-values-db/graph-values-db");
  private static final int P_ROWS = 2500;
  private static final int Q_ROWS = 40;

  private static PipelineFixture fixture;

  @BeforeAll
  static void open() {
    fixture = PipelineFixture.open(DATABASE);
  }

  @AfterAll
  static void close() {
    fixture.close();
  }

  private static List<List<Object>> query(String cypher) {
    List<List<Object>> rows = new ArrayList<>();
    try (Database database = Database.open(DATABASE);
        Connection connection = database.connect();
        QueryResults.Rows result = QueryResults.materialize(connection.query(cypher))) {
      for (Object[] row : result.rows()) {
        rows.add(Arrays.asList(row));
      }
    }
    return rows;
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

  // ---------------------------------------------------------------------------------------------
  // Multi-table scans read an absent property as null.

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

  // ---------------------------------------------------------------------------------------------
  // Single-table scan, primary-key scan, and lookup still require every property.

  /** A node table source that does not store {@code hidden}, though the catalog declares it. */
  private record HiddenColumn(NodeTableSource table, String hidden) implements NodeTableSource {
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
      String name = table.columnName(columnId);
      return name.equalsIgnoreCase(hidden) ? "not stored " + name : name;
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
    public IndexReadContext newIndexReadContext(MemoryGovernor governor) {
      return table.newIndexReadContext(governor);
    }

    @Override
    public long lookupPrimaryKey(ValueVector keys, int position, IndexReadContext context) {
      return table.lookupPrimaryKey(keys, position, context);
    }

    @Override
    public NodeTableScan scan(
        ReadSnapshot snapshot,
        List<Integer> columnIds,
        Map<Integer, ColumnPredicateSet> predicates,
        SemiMask semiMask,
        ScanRowFilter rowFilter,
        MemoryGovernor governor,
        MemoryScope scope) {
      return table.scan(snapshot, columnIds, predicates, semiMask, rowFilter, governor, scope);
    }
  }

  private static long nodeTableId(String name) {
    for (NodeTableSource table : fixture.storage.nodeTables().values()) {
      if (table.tableName().equals(name)) {
        return table.tableId();
      }
    }
    throw new AssertionError("no node table " + name);
  }

  /** The fixture's storage view with node table {@code tableName} replaced by {@code source}. */
  private static StorageView withNodeTable(String tableName, NodeTableSource source) {
    Map<Long, NodeTableSource> nodes = new HashMap<>(fixture.storage.nodeTables());
    nodes.put(nodeTableId(tableName), source);
    return new StorageView(fixture.storage.catalog(), nodes, fixture.storage.relTables());
  }

  private static StorageView qWithoutFlag() {
    long q = nodeTableId("Q");
    return withNodeTable("Q", new HiddenColumn(fixture.storage.nodeTables().get(q), "flag"));
  }

  private static LogicalOperator find(LogicalOperator operator, Predicate<LogicalOperator> test) {
    if (test.test(operator)) {
      return operator;
    }
    for (LogicalOperator child : operator.children()) {
      LogicalOperator found = find(child, test);
      if (found != null) {
        return found;
      }
    }
    return null;
  }

  private static void assertRejected(
      SupportEntry entry, String table, LogicalPlan plan, StorageView view) {
    UnsupportedFeatureException failure =
        assertThrows(UnsupportedFeatureException.class, () -> PhysicalMapper.map(plan, view));
    assertEquals(entry.diagnosticId(), failure.diagnosticId(), failure.getMessage());
    assertTrue(
        failure.getMessage().contains("flag is absent from table " + table), failure.getMessage());
  }

  @Test
  void aSingleTableScanStillRejectsAPropertyItsTableDoesNotStore() {
    LogicalPlan plan = fixture.optimize("MATCH (n:Q) RETURN n.id, n.flag");
    LogicalOperator scan =
        find(
            plan.root(),
            operator ->
                operator instanceof LogicalOperator.ScanNodeTable s
                    && s.scanType() == ScanNodeTableType.SCAN
                    && s.tableIds().size() == 1);
    assertNotNull(scan, plan.explain());
    PhysicalMapper.map(plan, fixture.storage);
    assertRejected(ProcessorContracts.SCAN_NODE_TABLE, "Q", plan, qWithoutFlag());
  }

  @Test
  void aMultiTableScanStillRejectsAPropertyNoScannedTableStores() {
    LogicalPlan plan = fixture.optimize("MATCH (n:P:Q) RETURN n.flag");
    PhysicalMapper.map(plan, fixture.storage);
    UnsupportedFeatureException failure =
        assertThrows(
            UnsupportedFeatureException.class, () -> PhysicalMapper.map(plan, qWithoutFlag()));
    assertEquals(ProcessorContracts.SCAN_NODE_TABLE.diagnosticId(), failure.diagnosticId());
    assertTrue(failure.getMessage().contains("flag is absent from table"), failure.getMessage());
  }

  @Test
  void aPrimaryKeyScanStillRejectsAPropertyItsTableDoesNotStore() {
    LogicalPlan plan = fixture.optimize("MATCH (n:Q) WHERE n.id = 1004 RETURN n.flag");
    assertNotNull(
        find(
            plan.root(),
            operator ->
                operator instanceof LogicalOperator.ScanNodeTable s
                    && s.scanType() == ScanNodeTableType.PRIMARY_KEY_SCAN),
        plan.explain());
    PhysicalMapper.map(plan, fixture.storage);
    assertRejected(ProcessorContracts.PRIMARY_KEY_SCAN_NODE_TABLE, "Q", plan, qWithoutFlag());
  }

  @Test
  void aPrimaryKeyLookupStillRejectsAPropertyItsTableDoesNotStore() {
    LogicalPlan plan = fixture.optimize("MATCH (a:P)-[:LIKES]->(b:Q) WHERE a.id = 5 RETURN b.flag");
    assertNotNull(
        find(plan.root(), operator -> operator instanceof LogicalOperator.QueryPrimaryKeyLookup),
        plan.explain());
    PhysicalMapper.map(plan, fixture.storage);
    // The lookup contract is implemented and the planner offers it only over stored properties,
    // so a property storage lacks fails as a planner invariant before any execution.
    StorageView view = qWithoutFlag();
    PlannerInvariantException failure =
        assertThrows(PlannerInvariantException.class, () -> PhysicalMapper.map(plan, view));
    assertEquals(
        "QUERY_PRIMARY_KEY_LOOKUP property b.flag is absent from table Q", failure.getMessage());
  }

  // ---------------------------------------------------------------------------------------------
  // The scan operators take each slot's layout from the tables that store it and fail on a
  // conflict.

  /** {@code table} with the layout of every slot projecting {@code column} replaced. */
  private record ConflictingNodeLayout(NodeTableSource table, int column, VectorLayout layout)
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
      List<VectorLayout> layouts = new ArrayList<>(table.scanVectorLayouts(columnIds));
      for (int slot = 0; slot < columnIds.length; slot++) {
        if (columnIds[slot] == column) {
          layouts.set(slot, layout);
        }
      }
      return layouts;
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
    public IndexReadContext newIndexReadContext(MemoryGovernor governor) {
      return table.newIndexReadContext(governor);
    }

    @Override
    public long lookupPrimaryKey(ValueVector keys, int position, IndexReadContext context) {
      return table.lookupPrimaryKey(keys, position, context);
    }

    @Override
    public NodeTableScan scan(
        ReadSnapshot snapshot,
        List<Integer> columnIds,
        Map<Integer, ColumnPredicateSet> predicates,
        SemiMask semiMask,
        ScanRowFilter rowFilter,
        MemoryGovernor governor,
        MemoryScope scope) {
      return table.scan(snapshot, columnIds, predicates, semiMask, rowFilter, governor, scope);
    }
  }

  private static int columnNamed(NodeTableSource table, String name) {
    for (int column = 0; column < table.columnCount(); column++) {
      if (table.columnName(column).equalsIgnoreCase(name)) {
        return column;
      }
    }
    throw new AssertionError(table.tableName() + " has no column " + name);
  }

  @Test
  void aMultiTableNodeScanFailsOnAConflictingSlotLayout() {
    LogicalPlan plan = fixture.optimize("MATCH (n:P:Q) RETURN n.name");
    PhysicalMapper.map(plan, fixture.storage);
    NodeTableSource q = fixture.storage.nodeTables().get(nodeTableId("Q"));
    StorageView conflicting =
        withNodeTable(
            "Q",
            new ConflictingNodeLayout(q, columnNamed(q, "name"), VectorLayout.fixedWidth(8, true)));
    IllegalStateException failure =
        assertThrows(IllegalStateException.class, () -> PhysicalMapper.map(plan, conflicting));
    assertTrue(
        failure.getMessage().startsWith("multi-table node scan: ")
            && failure.getMessage().endsWith(" to a different vector layout than the other tables"),
        failure.getMessage());
  }

  /** A relationship scan reporting {@code layout} for every slot that projects {@code column}. */
  private record ConflictingRelScan(RelTableScan scan, List<VectorLayout> layouts)
      implements RelTableScan {
    @Override
    public List<VectorLayout> vectorLayouts() {
      return layouts;
    }

    @Override
    public ScanMetrics metrics() {
      return scan.metrics();
    }

    @Override
    public void init(ValueVector bound) {
      scan.init(bound);
    }

    @Override
    public int next(DataChunk output) {
      return scan.next(output);
    }

    @Override
    public int servedParentCount() {
      return scan.servedParentCount();
    }

    @Override
    public int[] servedParentPositions() {
      return scan.servedParentPositions();
    }

    @Override
    public long[] prefixOffsets() {
      return scan.prefixOffsets();
    }

    @Override
    public void close() {
      scan.close();
    }
  }

  /** {@code table} whose scans report {@code layout} for every slot projecting {@code column}. */
  private record ConflictingRelLayout(RelTableSource table, int column, VectorLayout layout)
      implements RelTableSource {
    @Override
    public String tableName() {
      return table.tableName();
    }

    @Override
    public long relTableId() {
      return table.relTableId();
    }

    @Override
    public long srcTableId() {
      return table.srcTableId();
    }

    @Override
    public long dstTableId() {
      return table.dstTableId();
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
    public boolean stores(RelDirection direction) {
      return table.stores(direction);
    }

    @Override
    public List<RelDirection> storedDirections() {
      return table.storedDirections();
    }

    @Override
    public RelTableScan scan(
        ReadSnapshot snapshot,
        RelDirection direction,
        List<Integer> columnIds,
        SemiMask mask,
        ScanRowFilter rowFilter,
        MemoryGovernor governor,
        MemoryScope scope) {
      RelTableScan scan =
          table.scan(snapshot, direction, columnIds, mask, rowFilter, governor, scope);
      List<VectorLayout> layouts = new ArrayList<>(scan.vectorLayouts());
      for (int slot = 0; slot < columnIds.size(); slot++) {
        if (columnIds.get(slot) == column) {
          layouts.set(slot, layout);
        }
      }
      return new ConflictingRelScan(scan, layouts);
    }

    @Override
    public List<VectorLayout> scanVectorLayouts(int[] columnIds) {
      List<VectorLayout> layouts = new ArrayList<>(table.scanVectorLayouts(columnIds));
      for (int slot = 0; slot < columnIds.length; slot++) {
        if (columnIds[slot] == column) {
          layouts.set(slot, layout);
        }
      }
      return layouts;
    }

    @Override
    public long degree(
        ReadSnapshot snapshot, MemoryGovernor governor, RelDirection direction, long nodeOffset) {
      return table.degree(snapshot, governor, direction, nodeOffset);
    }

    @Override
    public long count(
        ReadSnapshot snapshot,
        MemoryGovernor governor,
        RelDirection direction,
        long start,
        long endExclusive) {
      return table.count(snapshot, governor, direction, start, endExclusive);
    }
  }

  private static <T extends Throwable> T cause(Throwable failure, Class<T> type) {
    for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
      if (type.isInstance(cause)) {
        return type.cast(cause);
      }
    }
    return null;
  }

  @Test
  void aMultiTableExtendFailsOnAConflictingSlotLayout() {
    String cypher = "MATCH (a:P)-[r:KNOWS|LIKES]->(b) RETURN r.w";
    // 358 KNOWS sources with two edges each, and 40 LIKES edges from P.
    assertEquals(
        716 + 40,
        fixture
            .execute(PhysicalMapper.map(fixture.optimize(cypher), fixture.storage), 1)
            .rows()
            .size());
    Map<Long, List<RelTableSource>> rels = new HashMap<>();
    for (Map.Entry<Long, List<RelTableSource>> group : fixture.storage.relTables().entrySet()) {
      List<RelTableSource> tables = new ArrayList<>();
      for (RelTableSource table : group.getValue()) {
        if (table.tableName().equals("LIKES")) {
          int w = -1;
          for (int column = 2; column < table.columnCount(); column++) {
            if (table.columnName(column).equalsIgnoreCase("w")) {
              w = column;
            }
          }
          tables.add(new ConflictingRelLayout(table, w, VectorLayout.utf8(true)));
        } else {
          tables.add(table);
        }
      }
      rels.put(group.getKey(), tables);
    }
    StorageView conflicting =
        new StorageView(fixture.storage.catalog(), fixture.storage.nodeTables(), rels);
    PhysicalPlan plan = PhysicalMapper.map(fixture.optimize(cypher), conflicting);
    RuntimeException failure = assertThrows(RuntimeException.class, () -> fixture.execute(plan, 1));
    IllegalStateException conflict = cause(failure, IllegalStateException.class);
    assertNotNull(conflict, failure.toString());
    assertEquals(
        "extend r: the scanned tables decode slot 1 to different vector layouts",
        conflict.getMessage());
  }
}
