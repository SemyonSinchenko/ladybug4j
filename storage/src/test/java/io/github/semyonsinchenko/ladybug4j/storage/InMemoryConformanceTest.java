package io.github.semyonsinchenko.ladybug4j.storage;

import static io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog.property;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.catalog.Catalog;
import io.github.semyonsinchenko.ladybug4j.catalog.CatalogEntry;
import io.github.semyonsinchenko.ladybug4j.catalog.CatalogSnapshot;
import io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog;
import io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog.Multiplicity;
import io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog.StoredDirections;
import io.github.semyonsinchenko.ladybug4j.catalog.testing.TestSchemas;
import io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatReader;
import io.github.semyonsinchenko.ladybug4j.common.contract.Limits;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.support.UnsupportedFeatureException;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorView;
import io.github.semyonsinchenko.ladybug4j.storage.spi.NodeTableScan;
import io.github.semyonsinchenko.ladybug4j.storage.spi.NodeTableSource;
import io.github.semyonsinchenko.ladybug4j.storage.spi.ReadSnapshot;
import io.github.semyonsinchenko.ladybug4j.storage.spi.RelTableScan;
import io.github.semyonsinchenko.ladybug4j.storage.spi.RelTableSource;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Compatibility tier: in-memory tables honor the storage read contracts the way native tables do.
 * Each in-memory table is built only from committed native captures and manifest facts, never by
 * reading the native database through this project's decoders; then both tables are driven with
 * identical calls and every batch, lookup, degree, and count must be equal. The catalog built in
 * code for each fixture's DDL must equal the decoded native catalog.
 */
class InMemoryConformanceTest {

  private static final Path NODE_SCAN = NodeScanFixtures.root();
  private static final Path CSR_SCAN = CsrFixtures.root();

  // ---------------------------------------------------------------------------------------------
  // Native side: the fixture opened the way Database.open does.

  /** One native fixture database with every table opened and its index store attached. */
  private static final class NativeDatabase implements AutoCloseable {
    final PageFile file;
    final BufferManager cache;
    final Catalog catalog;
    final Map<String, NodeTable> nodes = new LinkedHashMap<>();
    final Map<String, RelTable> rels = new LinkedHashMap<>();
    final IndexStore indexes;
    final MemoryScope scope = MemoryScope.create("conformance", ScopeRole.QUERY);

    NativeDatabase(Path path) {
      file = PageFile.open(path);
      byte[] pageZero;
      try (PageFile.Lease lease = file.leaseHeaderPage()) {
        pageZero = lease.readPage(0);
      }
      DatabaseHeader header =
          DatabaseHeader.decode(FormatReader.over(pageZero, 0, DatabaseHeader.NATIVE_BYTE_WIDTH));
      catalog = CatalogReader.read(file, header);
      StorageMetadata metadata = StorageMetadataReader.read(file, header, catalog);
      cache = TestPageCaches.open(file);
      Map<Long, NodeTable> byId = new LinkedHashMap<>();
      Map<Long, Long> rows = new LinkedHashMap<>();
      for (StorageMetadata.NodeTableStorage table : metadata.nodeTables()) {
        CatalogEntry entry = catalog.tableEntriesById().get(table.tableId());
        NodeTable opened = NodeTable.open(entry, table, cache);
        byId.put(table.tableId(), opened);
        nodes.put(entry.name(), opened);
        rows.put(table.tableId(), table.declaredCardinality());
      }
      for (StorageMetadata.RelGroupStorage group : metadata.relGroups()) {
        CatalogEntry entry = catalog.tableEntriesById().get(group.groupId());
        RelGroup opened = RelGroup.open(entry, group, cache, rows, catalog.tableEntriesById());
        rels.put(entry.name(), opened.tables().getFirst());
      }
      indexes =
          IndexStore.open(
              file.acquireReadSnapshot(), catalog, metadata, byId, InMemoryReads.GOVERNOR, scope);
    }

    ReadSnapshot snapshot() {
      return file.acquireReadSnapshot();
    }

    @Override
    public void close() {
      try {
        indexes.close();
      } finally {
        try {
          cache.close();
        } finally {
          file.close();
        }
      }
    }
  }

  // ---------------------------------------------------------------------------------------------
  // In-memory side: built from captures and manifest facts only.

  @SuppressWarnings("unchecked")
  private static Map<String, Object> map(Object json) {
    return (Map<String, Object>) json;
  }

  @SuppressWarnings("unchecked")
  private static List<Object> list(Object json) {
    return (List<Object>) json;
  }

  private static long number(Object json) {
    return ((Number) json).longValue();
  }

  private static List<List<Object>> captureRows(Path file) {
    List<List<Object>> rows = new ArrayList<>();
    for (Object row : list(map(NodeScanFixtures.MiniJson.parse(file)).get("rows"))) {
      rows.add(list(row));
    }
    return rows;
  }

  /** The offset of an {@code id(n)} rendering {@code <tableID>:<offset>}. */
  private static long offsetOf(Object internalId) {
    String text = (String) internalId;
    return Long.parseLong(text.substring(text.indexOf(':') + 1));
  }

  private static Object int64(Object text) {
    return text == null ? null : Long.parseLong((String) text);
  }

  private static Object bool(Object text) {
    return text == null ? null : Boolean.valueOf("True".equals(text));
  }

  private static Object date(Object text) {
    return text == null ? null : LocalDate.parse((String) text);
  }

  private static TestCatalog scanDbSchema() {
    return new TestCatalog()
        .node(
            "person",
            "id",
            property("id", LogicalTypeId.INT64),
            property("i", LogicalTypeId.INT64),
            property("w", LogicalTypeId.INT64),
            property("b", LogicalTypeId.BOOL),
            property("k", LogicalTypeId.INT64),
            property("s", LogicalTypeId.STRING),
            property("d", LogicalTypeId.DATE))
        .node(
            "tag",
            "id",
            property("id", LogicalTypeId.INT64),
            property("name", LogicalTypeId.STRING))
        .entryOrder("tag", "person");
  }

  /** {@code scan-db}: {@code person} and {@code tag} from their full-projection captures. */
  private static InMemoryTables scanDb() {
    List<List<Object>> person =
        captureRows(NODE_SCAN.resolve("scan-db/full-projection-person.expected.json"));
    int rows = person.size();
    Object[][] columns = new Object[7][rows];
    for (List<Object> row : person) {
      int offset = (int) offsetOf(row.get(0));
      columns[0][offset] = int64(row.get(1));
      columns[1][offset] = int64(row.get(2));
      columns[2][offset] = int64(row.get(3));
      columns[3][offset] = bool(row.get(4));
      columns[4][offset] = int64(row.get(5));
      columns[5][offset] = row.get(6);
      columns[6][offset] = date(row.get(7));
    }
    List<List<Object>> tag =
        captureRows(NODE_SCAN.resolve("scan-db/full-projection-tag.expected.json"));
    Object[] tagIds = new Object[tag.size()];
    Object[] tagNames = new Object[tag.size()];
    for (List<Object> row : tag) {
      int offset = (int) offsetOf(row.get(0));
      tagIds[offset] = int64(row.get(1));
      tagNames[offset] = row.get(2);
    }
    String[] names = {"id", "i", "w", "b", "k", "s", "d"};
    InMemoryTables.Builder builder = InMemoryTables.builder(scanDbSchema());
    for (int c = 0; c < names.length; c++) {
      builder.column("person", names[c], columns[c]);
    }
    return builder.column("tag", "id", tagIds).column("tag", "name", tagNames).build();
  }

  private static TestCatalog scanDeletesSchema() {
    return new TestCatalog()
        .node("dl", "id", property("id", LogicalTypeId.INT64), property("v", LogicalTypeId.INT64));
  }

  /**
   * {@code scan-deletes-db}: survivors from the full-projection capture. The deleted offsets are
   * the manifest's {@code deletesCheck.deletionSessions} ranges within {@code
   * tables.dl.cardinality} rows; by the manifest's row-order fact (insertion order of ascending
   * ids, offset == id for survivors) a deleted row's key is its offset. Its other values are never
   * visible, so they are left null.
   */
  private static InMemoryTables scanDeletesDb() {
    Map<String, Object> db =
        map(map(map(NodeScanFixtures.manifest()).get("databases")).get("scan-deletes-db"));
    int cardinality = (int) number(map(map(db.get("tables")).get("dl")).get("cardinality"));
    TreeSet<Long> deleted = new TreeSet<>();
    for (Object session : map(map(db.get("deletesCheck")).get("deletionSessions")).values()) {
      for (Object range : list(session)) {
        for (long offset = number(list(range).get(0));
            offset < number(list(range).get(1));
            offset++) {
          deleted.add(offset);
        }
      }
    }
    Object[] ids = new Object[cardinality];
    Object[] values = new Object[cardinality];
    for (long offset : deleted) {
      ids[(int) offset] = offset;
    }
    List<List<Object>> rows =
        captureRows(NODE_SCAN.resolve("scan-deletes-db/full-projection-dl.expected.json"));
    assertEquals(
        cardinality - deleted.size(), rows.size(), "survivors and deletions cover the table");
    for (List<Object> row : rows) {
      int offset = (int) offsetOf(row.get(0));
      assertTrue(!deleted.contains((long) offset), "a captured survivor is not deleted");
      ids[offset] = int64(row.get(1));
      values[offset] = int64(row.get(2));
    }
    long[] deletedOffsets = new long[deleted.size()];
    int i = 0;
    for (long offset : deleted) {
      deletedOffsets[i++] = offset;
    }
    return InMemoryTables.builder(scanDeletesSchema())
        .column("dl", "id", ids)
        .column("dl", "v", values)
        .deleted("dl", deletedOffsets)
        .build();
  }

  private static TestCatalog csrDeletesSchema() {
    return new TestCatalog()
        .node("del", "id", property("id", LogicalTypeId.INT64))
        .rel("dr", "del", "del", property("w", LogicalTypeId.INT64))
        .entryOrder("dr", "del");
  }

  /** Node offsets {@code 0..rows-1} as their INT64 keys: the manifest's {@code idEqualsOffset}. */
  private static Object[] idsEqualToOffsets(int rows) {
    Object[] ids = new Object[rows];
    for (int i = 0; i < rows; i++) {
      ids[i] = (long) i;
    }
    return ids;
  }

  /**
   * {@code csr-deletes-db}: {@code del} rows from {@code tables.del} ({@code idEqualsOffset}), live
   * edges with their relationship offsets and {@code w} from the {@code dr-fwd-list-*} captures.
   * The manifest's {@code deletedEdges} carry no relationship offsets; they take the gaps of {@code
   * [0, nextRelOffset)} in manifest order. Which gap a deleted edge holds is unobservable, since
   * native checkpoints remove deleted edges from the CSR and no read returns them.
   */
  private static InMemoryTables csrDeletesDb() {
    Map<String, Object> db =
        map(map(map(CsrFixtures.manifest()).get("databases")).get("csr-deletes-db"));
    int nodes = (int) number(map(map(db.get("tables")).get("del")).get("rows"));
    int nextRelOffset = (int) number(map(map(db.get("relations")).get("dr")).get("nextRelOffset"));
    Object[][] edges = new Object[nextRelOffset][];
    for (int source = 0; source < nodes; source++) {
      for (List<Object> row :
          captureRows(
              CSR_SCAN.resolve("csr-deletes-db/dr-fwd-list-" + source + ".expected.json"))) {
        int rel = (int) offsetOf(row.get(1));
        edges[rel] = new Object[] {int64(row.get(0)), int64(row.get(2)), int64(row.get(3))};
      }
    }
    List<Integer> gaps = new ArrayList<>();
    for (int rel = 0; rel < nextRelOffset; rel++) {
      if (edges[rel] == null) {
        gaps.add(rel);
      }
    }
    List<Object> deletedEdges = list(db.get("deletedEdges"));
    assertEquals(deletedEdges.size(), gaps.size(), "every gap is a deleted edge");
    for (int k = 0; k < gaps.size(); k++) {
      Map<String, Object> edge = map(deletedEdges.get(k));
      edges[gaps.get(k)] =
          new Object[] {number(edge.get("from")), number(edge.get("to")), number(edge.get("w"))};
    }
    InMemoryTables.Builder builder =
        InMemoryTables.builder(csrDeletesSchema()).column("del", "id", idsEqualToOffsets(nodes));
    for (Object[] edge : edges) {
      builder.edge("dr", ((Number) edge[0]).longValue(), ((Number) edge[1]).longValue(), edge[2]);
    }
    int[] deleted = new int[gaps.size()];
    for (int k = 0; k < deleted.length; k++) {
      deleted[k] = gaps.get(k);
    }
    return builder.deletedEdges("dr", deleted).build();
  }

  private static TestCatalog csrDirectionSchema() {
    return new TestCatalog()
        .node("d", "id", property("id", LogicalTypeId.INT64))
        .rel(
            "fwd_only",
            "d",
            "d",
            StoredDirections.FWD,
            Multiplicity.MANY,
            Multiplicity.MANY,
            property("w", LogicalTypeId.INT64))
        .rel(
            "bwd_only",
            "d",
            "d",
            StoredDirections.BWD,
            Multiplicity.MANY,
            Multiplicity.MANY,
            property("w", LogicalTypeId.INT64))
        .entryOrder("bwd_only", "fwd_only", "d");
  }

  /**
   * {@code csr-direction-db}: {@code fwd_only} edges from the {@code fwd-only-lists} capture. The
   * manifest records {@code bwdOnlyCheckpointed: false} (native checkpoints no group for the
   * BWD-only table), so {@code bwd_only} holds no edges on either side.
   */
  private static InMemoryTables csrDirectionDb() {
    Map<String, Object> db =
        map(map(map(CsrFixtures.manifest()).get("databases")).get("csr-direction-db"));
    assertEquals(false, db.get("bwdOnlyCheckpointed"));
    int nodes = (int) number(map(map(db.get("tables")).get("d")).get("rows"));
    List<List<Object>> rows =
        captureRows(CSR_SCAN.resolve("csr-direction-db/fwd-only-lists.expected.json"));
    Object[][] edges = new Object[rows.size()][];
    for (List<Object> row : rows) {
      edges[(int) offsetOf(row.get(1))] =
          new Object[] {int64(row.get(0)), int64(row.get(2)), int64(row.get(3))};
    }
    InMemoryTables.Builder builder =
        InMemoryTables.builder(csrDirectionSchema()).column("d", "id", idsEqualToOffsets(nodes));
    for (Object[] edge : edges) {
      builder.edge(
          "fwd_only", ((Number) edge[0]).longValue(), ((Number) edge[1]).longValue(), edge[2]);
    }
    return builder.build();
  }

  /**
   * {@code csr-scan-db} {@code knows}, for lists longer than one batch (2047, 2048, and 2049
   * children). Edges come from the manifest's forward {@code adjacency} ({@code [neighbor,
   * relationship offset]} per bound node) and are cross-checked against its backward adjacency.
   * Only the neighbor and relationship IDs are compared: {@code w}, {@code note} and {@code ts} are
   * captured for a few lists only. {@code place} and {@code bulk} are declared only to give {@code
   * knows} its native OIDs; they hold no rows here.
   */
  private static InMemoryTables csrScanKnows() {
    Map<String, Object> db =
        map(map(map(CsrFixtures.manifest()).get("databases")).get("csr-scan-db"));
    int people = (int) number(map(map(db.get("tables")).get("person")).get("rows"));
    int nextRelOffset =
        (int) number(map(map(db.get("relations")).get("knows")).get("nextRelOffset"));
    Map<String, Object> adjacency = map(map(db.get("adjacency")).get("knows"));
    long[][] edges = new long[nextRelOffset][];
    for (Object entry : list(map(adjacency.get("0")).get("group-0"))) {
      long source = number(list(entry).get(0));
      for (Object child : list(list(entry).get(1))) {
        edges[(int) number(list(child).get(1))] = new long[] {source, number(list(child).get(0))};
      }
    }
    for (Object entry : list(map(adjacency.get("1")).get("group-0"))) {
      long destination = number(list(entry).get(0));
      for (Object child : list(list(entry).get(1))) {
        long[] edge = edges[(int) number(list(child).get(1))];
        assertArrayEquals(new long[] {number(list(child).get(0)), destination}, edge);
      }
    }
    TestCatalog schema =
        new TestCatalog()
            .node("person", "id", property("id", LogicalTypeId.INT64))
            .node("place", "id", property("id", LogicalTypeId.INT64))
            .node("bulk", "id", property("id", LogicalTypeId.INT64))
            .rel("knows", "person", "person");
    InMemoryTables.Builder builder =
        InMemoryTables.builder(schema).column("person", "id", idsEqualToOffsets(people));
    for (long[] edge : edges) {
      builder.edge("knows", edge[0], edge[1]);
    }
    return builder.build();
  }

  // ---------------------------------------------------------------------------------------------
  // Drivers: identical calls on both sides, results as Java values.

  private static List<List<List<Object>>> drain(NodeTableScan scan, DataChunk chunk) {
    List<List<List<Object>>> batches = new ArrayList<>();
    while (scan.next(chunk)) {
      batches.add(InMemoryReads.rows(chunk));
    }
    return batches;
  }

  /** The whole-table scan, then every aligned window opened as its own range. */
  private static List<Object> nodeScans(
      NodeTableSource table,
      ReadSnapshot snapshot,
      List<Integer> projection,
      Map<Integer, ColumnPredicateSet> predicates,
      SemiMask mask) {
    List<Object> out = new ArrayList<>();
    try (NodeTableScan scan =
            table.scan(
                snapshot,
                projection,
                predicates,
                mask,
                null,
                InMemoryReads.GOVERNOR,
                InMemoryReads.SCOPE);
        DataChunk chunk = InMemoryReads.chunk(scan.vectorLayouts())) {
      out.add(scan.vectorLayouts());
      out.add(drain(scan, chunk));
      for (long start = 0; start < table.cardinality(); start += Limits.DEFAULT_VECTOR_CAPACITY) {
        scan.openRange(
            start, Math.min(table.cardinality(), start + Limits.DEFAULT_VECTOR_CAPACITY));
        out.add(drain(scan, chunk));
      }
      for (long offset = table.cardinality() - 1; offset >= 0; offset -= 7) {
        out.add(scan.lookup(offset, chunk));
        out.add(InMemoryReads.rows(chunk));
      }
      out.add(scan.metrics().morselsEmitted());
      out.add(scan.metrics().rowsDroppedByVisibility());
      out.add(scan.metrics().rowsDroppedBySemiMask());
    }
    return out;
  }

  private static SemiMask everyThird(long rows) {
    SemiMask mask = TestSemiMasks.create(rows);
    for (long offset = 0; offset < rows; offset += 3) {
      mask.mask(offset);
    }
    mask.enable();
    return mask;
  }

  private static void assertSameNodeScans(
      String what, NodeTableSource expected, NodeTableSource actual, ReadSnapshot snapshot) {
    assertEquals(expected.cardinality(), actual.cardinality(), what + " cardinality");
    assertEquals(expected.numNodeGroups(), actual.numNodeGroups(), what + " node groups");
    for (int g = 0; g < expected.numNodeGroups(); g++) {
      assertEquals(
          expected.numRowsInNodeGroup(g), actual.numRowsInNodeGroup(g), what + " group rows");
    }
    List<Integer> all = new ArrayList<>();
    all.add(NodeTableSource.INTERNAL_ID_COLUMN_ID);
    for (int c = 0; c < expected.columnCount(); c++) {
      all.add(c);
    }
    List<List<Integer>> projections =
        List.of(all, List.of(expected.columnCount() - 1, NodeTableSource.INTERNAL_ID_COLUMN_ID));
    for (List<Integer> projection : projections) {
      for (SemiMask mask : Arrays.asList(null, everyThird(expected.cardinality()))) {
        String label = what + " " + projection + (mask == null ? "" : " masked");
        assertEquals(
            nodeScans(expected, snapshot, projection, Map.of(), mask),
            nodeScans(actual, snapshot, projection, Map.of(), mask),
            label);
      }
    }
    for (long offset = -1; offset <= expected.cardinality(); offset++) {
      assertEquals(
          expected.isVisible(offset), actual.isVisible(offset), what + " visible " + offset);
    }
  }

  /** One extend batch: child rows, served parent positions, and prefix offsets. */
  private record Extended(List<List<Object>> rows, List<Integer> parents, List<Long> prefix) {}

  private static List<Extended> extend(
      RelTableSource table,
      ReadSnapshot snapshot,
      RelDirection direction,
      List<Integer> projection,
      SemiMask mask,
      long boundTableId,
      long[] bound) {
    List<Extended> batches = new ArrayList<>();
    try (RelTableScan scan =
            table.scan(
                snapshot,
                direction,
                projection,
                mask,
                null,
                InMemoryReads.GOVERNOR,
                InMemoryReads.SCOPE);
        DataChunk out = InMemoryReads.chunk(scan.vectorLayouts())) {
      for (int from = 0; from < bound.length; from += Limits.DEFAULT_VECTOR_CAPACITY) {
        long[] slice =
            Arrays.copyOfRange(
                bound, from, Math.min(bound.length, from + Limits.DEFAULT_VECTOR_CAPACITY));
        try (DataChunk boundChunk = InMemoryReads.bound(boundTableId, slice)) {
          scan.init(boundChunk.vector(0));
          int children;
          while ((children = scan.next(out)) >= 0) {
            assertEquals(children, out.rowCount());
            assertEquals(scan.servedParentCount(), scan.servedParentPositions().length);
            List<Integer> parents = new ArrayList<>();
            for (int p : scan.servedParentPositions()) {
              parents.add(p);
            }
            List<Long> prefix = new ArrayList<>();
            for (long p : scan.prefixOffsets()) {
              prefix.add(p);
            }
            batches.add(new Extended(InMemoryReads.rows(out), parents, prefix));
          }
          batches.add(null);
        }
      }
    }
    return batches;
  }

  private static long[] boundOrders(long rows, int order) {
    List<Long> offsets = new ArrayList<>();
    for (long n = 0; n < rows; n++) {
      if (order != 2 || n % 3 == 0) {
        offsets.add(order == 1 ? rows - 1 - n : n);
      }
    }
    long[] out = new long[offsets.size()];
    for (int i = 0; i < out.length; i++) {
      out[i] = offsets.get(i);
    }
    return out;
  }

  private static void assertSameExtends(
      String what,
      RelTableSource expected,
      RelTableSource actual,
      ReadSnapshot snapshot,
      List<Integer> projection,
      long srcRows,
      long dstRows) {
    assertEquals(expected.storedDirections(), actual.storedDirections(), what + " directions");
    assertEquals(expected.relTableId(), actual.relTableId(), what + " relationship table ID");
    for (RelDirection direction : expected.storedDirections()) {
      boolean forward = direction == RelDirection.FWD;
      long boundRows = forward ? srcRows : dstRows;
      long boundTable = forward ? expected.srcTableId() : expected.dstTableId();
      for (int order = 0; order < 3; order++) {
        for (SemiMask mask : Arrays.asList(null, everyThird(forward ? dstRows : srcRows))) {
          long[] bound = boundOrders(boundRows, order);
          String label =
              what + " " + direction + " order " + order + (mask == null ? "" : " masked");
          try (RelTableScan nativeScan =
                  expected.scan(
                      snapshot,
                      direction,
                      projection,
                      mask,
                      null,
                      InMemoryReads.GOVERNOR,
                      InMemoryReads.SCOPE);
              RelTableScan memoryScan =
                  actual.scan(
                      snapshot,
                      direction,
                      projection,
                      mask,
                      null,
                      InMemoryReads.GOVERNOR,
                      InMemoryReads.SCOPE)) {
            assertEquals(
                nativeScan.vectorLayouts(), memoryScan.vectorLayouts(), label + " layouts");
          }
          assertEquals(
              extend(expected, snapshot, direction, projection, mask, boundTable, bound),
              extend(actual, snapshot, direction, projection, mask, boundTable, bound),
              label);
        }
      }
      for (long node = 0; node < boundRows; node++) {
        assertEquals(
            expected.degree(snapshot, InMemoryReads.GOVERNOR, direction, node),
            actual.degree(snapshot, InMemoryReads.GOVERNOR, direction, node),
            what + " " + direction + " degree " + node);
      }
      assertEquals(
          expected.count(snapshot, InMemoryReads.GOVERNOR, direction, 0, boundRows),
          actual.count(snapshot, InMemoryReads.GOVERNOR, direction, 0, boundRows),
          what + " " + direction + " count");
    }
    for (RelDirection direction : List.of(RelDirection.FWD, RelDirection.BWD)) {
      if (expected.stores(direction)) {
        continue;
      }
      UnsupportedFeatureException nativeRefusal =
          assertThrows(
              UnsupportedFeatureException.class,
              () ->
                  expected.scan(
                      snapshot,
                      direction,
                      projection,
                      null,
                      null,
                      InMemoryReads.GOVERNOR,
                      InMemoryReads.SCOPE));
      UnsupportedFeatureException memoryRefusal =
          assertThrows(
              UnsupportedFeatureException.class,
              () ->
                  actual.scan(
                      snapshot,
                      direction,
                      projection,
                      null,
                      null,
                      InMemoryReads.GOVERNOR,
                      InMemoryReads.SCOPE));
      assertEquals(nativeRefusal.getMessage(), memoryRefusal.getMessage(), what + " refusal");
      assertEquals(nativeRefusal.diagnosticId(), memoryRefusal.diagnosticId(), what + " refusal");
    }
  }

  /** Looks up each key on both tables: every key of the capture plus absent keys. */
  private static void assertSameLookups(
      String what, NodeTableSource expected, NodeTableSource actual, long[] keys) {
    try (IndexReadContext nativeContext = expected.newIndexReadContext(InMemoryReads.GOVERNOR);
        IndexReadContext memoryContext = actual.newIndexReadContext(InMemoryReads.GOVERNOR);
        DataChunk chunk = InMemoryReads.chunk(List.of(VectorLayout.fixedWidth(8, true)))) {
      for (int from = 0; from < keys.length; from += Limits.DEFAULT_VECTOR_CAPACITY) {
        int count = Math.min(Limits.DEFAULT_VECTOR_CAPACITY, keys.length - from);
        chunk.reset(count);
        VectorView view = chunk.vector(0).openWriteView(0, count);
        view.fillAllValid();
        for (int i = 0; i < count; i++) {
          view.setLong(i, keys[from + i]);
        }
        chunk.vector(0).setBaseAndCount(0, count);
        for (int i = 0; i < count; i++) {
          assertEquals(
              expected.lookupPrimaryKey(chunk.vector(0), i, nativeContext),
              actual.lookupPrimaryKey(chunk.vector(0), i, memoryContext),
              what + " key " + keys[from + i]);
          nativeContext.endWindow();
          memoryContext.endWindow();
        }
      }
    }
    assertEquals(IndexAccessMode.REBUILT, actual.indexDescriptor("_PK").effectiveMode());
  }

  private static long[] keysWithAbsent(long rows) {
    long[] keys = new long[(int) rows + 4];
    for (int i = 0; i < rows; i++) {
      keys[i] = i;
    }
    keys[(int) rows] = rows;
    keys[(int) rows + 1] = -1;
    keys[(int) rows + 2] = Long.MIN_VALUE;
    keys[(int) rows + 3] = Long.MAX_VALUE;
    return keys;
  }

  // ---------------------------------------------------------------------------------------------
  // Conformance.

  @Test
  void nodeScansAndLookupsMatchScanDb() {
    InMemoryTables memory = scanDb();
    try (NativeDatabase db = new NativeDatabase(NodeScanFixtures.db("scan-db"))) {
      for (String table : List.of("person", "tag")) {
        assertSameNodeScans(table, db.nodes.get(table), memory.nodeTable(table), db.snapshot());
        assertSameLookups(
            table,
            db.nodes.get(table),
            memory.nodeTable(table),
            keysWithAbsent(db.nodes.get(table).cardinality()));
      }
    }
  }

  @Test
  void nodeScansAndLookupsMatchScanDeletesDb() {
    InMemoryTables memory = scanDeletesDb();
    try (NativeDatabase db = new NativeDatabase(NodeScanFixtures.db("scan-deletes-db"))) {
      NodeTable dl = db.nodes.get("dl");
      assertSameNodeScans("dl", dl, memory.nodeTable("dl"), db.snapshot());
      assertSameLookups("dl", dl, memory.nodeTable("dl"), keysWithAbsent(dl.cardinality()));
    }
  }

  @Test
  void extendsMatchCsrDeletesDb() {
    InMemoryTables memory = csrDeletesDb();
    try (NativeDatabase db = new NativeDatabase(CsrFixtures.db("csr-deletes-db"))) {
      long rows = db.nodes.get("del").cardinality();
      assertSameNodeScans("del", db.nodes.get("del"), memory.nodeTable("del"), db.snapshot());
      assertSameExtends(
          "dr",
          db.rels.get("dr"),
          memory.relTable("dr"),
          db.snapshot(),
          List.of(0, 1, 2),
          rows,
          rows);
      assertSameExtends(
          "dr ids",
          db.rels.get("dr"),
          memory.relTable("dr"),
          db.snapshot(),
          List.of(1, 0),
          rows,
          rows);
    }
  }

  @Test
  void extendsAndRefusalsMatchCsrDirectionDb() {
    InMemoryTables memory = csrDirectionDb();
    try (NativeDatabase db = new NativeDatabase(CsrFixtures.db("csr-direction-db"))) {
      long rows = db.nodes.get("d").cardinality();
      for (String rel : List.of("fwd_only", "bwd_only")) {
        assertSameExtends(
            rel,
            db.rels.get(rel),
            memory.relTable(rel),
            db.snapshot(),
            List.of(0, 1, 2),
            rows,
            rows);
      }
    }
  }

  @Test
  void listsLongerThanOneBatchSplitAsNatively() {
    InMemoryTables memory = csrScanKnows();
    try (NativeDatabase db = new NativeDatabase(CsrFixtures.db("csr-scan-db"))) {
      long rows = db.nodes.get("person").cardinality();
      assertSameExtends(
          "knows",
          db.rels.get("knows"),
          memory.relTable("knows"),
          db.snapshot(),
          List.of(0, 1),
          rows,
          rows);
    }
  }

  @Test
  void pushedPredicatesPlusAFilterGiveTheNativeRows() {
    InMemoryTables memory = scanDb();
    try (NativeDatabase db = new NativeDatabase(NodeScanFixtures.db("scan-db"))) {
      ReadSnapshot snapshot = db.snapshot();
      List<Integer> projection = List.of(NodeTableSource.INTERNAL_ID_COLUMN_ID, 0, 6);
      // id > 4000 and d >= 2080-01-01, re-applied by a filter as the planner keeps one.
      long dateBound = LocalDate.of(2080, 1, 1).toEpochDay();
      Map<Integer, ColumnPredicateSet> predicates =
          Map.of(
              1,
                  ColumnPredicateSet.of(
                      List.of(ColumnPredicate.compare(ColumnPredicate.GREATER_THAN, 4000))),
              2,
                  ColumnPredicateSet.of(
                      List.of(
                          ColumnPredicate.compare(
                              ColumnPredicate.GREATER_THAN_EQUALS, dateBound))));
      List<List<Object>> nativeRows =
          filtered(db.nodes.get("person"), snapshot, projection, predicates, dateBound);
      List<List<Object>> memoryRows =
          filtered(memory.nodeTable("person"), snapshot, projection, predicates, dateBound);
      assertTrue(!nativeRows.isEmpty());
      assertEquals(nativeRows, memoryRows);
    }
  }

  private static List<List<Object>> filtered(
      NodeTableSource table,
      ReadSnapshot snapshot,
      List<Integer> projection,
      Map<Integer, ColumnPredicateSet> predicates,
      long dateBound) {
    List<List<Object>> kept = new ArrayList<>();
    try (NodeTableScan scan =
            table.scan(
                snapshot,
                projection,
                predicates,
                null,
                null,
                InMemoryReads.GOVERNOR,
                InMemoryReads.SCOPE);
        DataChunk chunk = InMemoryReads.chunk(scan.vectorLayouts())) {
      for (List<List<Object>> batch : drain(scan, chunk)) {
        for (List<Object> row : batch) {
          if (row.get(1) != null
              && (Long) row.get(1) > 4000
              && row.get(2) != null
              && (Long) row.get(2) >= dateBound) {
            kept.add(row);
          }
        }
      }
    }
    return kept;
  }

  // ---------------------------------------------------------------------------------------------
  // Catalog built in code.

  /** The table names in the stored entry order, which the planner breaks some ties by. */
  private static List<String> entryNames(Catalog catalog) {
    List<String> names = new ArrayList<>();
    for (CatalogEntry entry : catalog.tables().entries()) {
      names.add(entry.name());
    }
    return names;
  }

  /** The catalog facts binder, planner, and storage read, per table, as comparable values. */
  private static Map<String, List<Object>> facts(Catalog catalog) {
    Map<String, List<Object>> facts = new java.util.TreeMap<>();
    for (CatalogEntry entry : catalog.tables().entries()) {
      List<Object> table = new ArrayList<>();
      table.add(entry.oid().value());
      table.add(entry.kind());
      table.add(entry.nativeTag());
      CatalogEntry.PropertyCollection properties = entry.payload().properties();
      table.add(properties.nextColumnId());
      table.add(properties.nextPropertyId());
      for (CatalogEntry.PropertyDefinition definition : properties.definitions()) {
        table.add(
            List.of(
                definition.propertyId(),
                definition.name(),
                definition.type().logicalCode(),
                definition.type().physicalCode(),
                definition.type().type(),
                properties.columnIdOf(definition.propertyId()),
                definition.defaultExpression()));
      }
      switch (entry.payload()) {
        case CatalogEntry.NodeTablePayload node -> table.add(node.primaryKeyName());
        case CatalogEntry.RelGroupPayload rel -> {
          table.add(rel.relTableInfos());
          table.add(List.of(rel.srcMultiplicityCode(), rel.dstMultiplicityCode()));
          table.add(rel.storageDirectionCode());
        }
        default -> throw new AssertionError("unexpected entry " + entry.name());
      }
      facts.put(entry.name(), table);
    }
    return facts;
  }

  @Test
  void catalogsBuiltInCodeMatchTheNativeCatalogs() {
    Map<Path, TestCatalog> schemas =
        Map.of(
            NodeScanFixtures.db("scan-db"), scanDbSchema(),
            NodeScanFixtures.db("scan-deletes-db"), scanDeletesSchema(),
            CsrFixtures.db("csr-deletes-db"), csrDeletesSchema(),
            CsrFixtures.db("csr-direction-db"), csrDirectionSchema());
    for (Map.Entry<Path, TestCatalog> schema : schemas.entrySet()) {
      try (NativeDatabase db = new NativeDatabase(schema.getKey())) {
        CatalogSnapshot built = schema.getValue().build();
        String what = schema.getKey().getFileName().toString();
        assertEquals(db.catalog.tables().nextOid(), built.catalog().tables().nextOid(), what);
        assertEquals(entryNames(db.catalog), entryNames(built.catalog()), what);
        assertEquals(facts(db.catalog), facts(built.catalog()), what);
      }
    }
  }

  /**
   * The shared test schemas that binder, planner, optimizer and {@code main} tests bind against
   * equal the native schema-only catalogs of the same DDL, with complete logical types.
   */
  @Test
  @SuppressWarnings("unchecked")
  void sharedTestSchemasMatchTheirNativeCatalogs(@TempDir Path tempDir) {
    Map<String, Object> manifest =
        (Map<String, Object>)
            FormatLedger.tinyJson(
                new String(
                    Fixtures.bytes("catalog/catalog-manifest.json"), StandardCharsets.UTF_8));
    Map<String, Object> databases = (Map<String, Object>) manifest.get("databases");
    Map<String, CatalogSnapshot> schemas = new LinkedHashMap<>();
    Map<String, Map<String, Object>> headers = new LinkedHashMap<>();
    schemas.put("bench-schema-only-db", TestSchemas.benchmark());
    headers.put(
        "bench-schema-only-db",
        (Map<String, Object>)
            ((Map<String, Object>) databases.get("bench-schema-only-db")).get("header"));
    Map<String, CatalogSnapshot> typed =
        Map.of(
            "integerWidths", TestSchemas.intWidths(),
            "floatTypes", TestSchemas.floatTypes(),
            "exactTypes", TestSchemas.exactTypes(),
            "temporalTypes", TestSchemas.temporalTypes(),
            "intervalTypes", TestSchemas.intervalTypes(),
            "parameterizedTypes", TestSchemas.typedDecl());
    for (Map.Entry<String, CatalogSnapshot> schema : typed.entrySet()) {
      Map<String, Object> record = (Map<String, Object>) manifest.get(schema.getKey());
      String name = String.valueOf(record.get("database"));
      schemas.put(name, schema.getValue());
      headers.put(name, (Map<String, Object>) record.get("header"));
    }
    for (Map.Entry<String, CatalogSnapshot> schema : schemas.entrySet()) {
      String name = schema.getKey();
      Path rebuilt = CatalogFixtures.rebuild(headers.get(name), name, tempDir);
      try (PageFile file = PageFile.open(rebuilt)) {
        byte[] pageZero;
        try (PageFile.Lease lease = file.leaseHeaderPage()) {
          pageZero = lease.readPage(0);
        }
        Catalog nativeCatalog =
            CatalogReader.read(
                file,
                DatabaseHeader.decode(
                    FormatReader.over(pageZero, 0, DatabaseHeader.NATIVE_BYTE_WIDTH)));
        Catalog built = schema.getValue().catalog();
        assertEquals(nativeCatalog.tables().nextOid(), built.tables().nextOid(), name);
        assertEquals(entryNames(nativeCatalog), entryNames(built), name);
        assertEquals(facts(nativeCatalog), facts(built), name);
      }
    }
  }
}
