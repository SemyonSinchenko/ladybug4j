package io.github.semyonsinchenko.ladybug4j.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.compat.InternalId;
import io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatException;
import io.github.semyonsinchenko.ladybug4j.common.contract.Limits;
import io.github.semyonsinchenko.ladybug4j.common.contract.NativeFormat;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorView;
import io.github.semyonsinchenko.ladybug4j.storage.model.RelDirection;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Mid-scale relationship expansions, degrees, and range counts in both stored directions equal the
 * oracle facts recorded in the manifest, including a hub list longer than one output batch.
 */
class MidScaleCsrTest {

  private MemoryScope scope;
  private MemoryGovernor governor;

  @BeforeEach
  void open() {
    scope = MemoryScope.create("mid-scale-csr", ScopeRole.QUERY);
    governor = new MemoryGovernor(256L << 20, new MemoryMetrics());
  }

  @AfterEach
  void close() {
    scope.close();
  }

  /** The children, neighbor checksum, and batch count of expanding {@code nodes}. */
  private record Expansion(long children, long neighborChecksum, long batches, long maxBatch) {}

  private Expansion expand(
      MidScaleFixtures.Opened opened, RelTable table, RelDirection direction, long[] nodes) {
    return expand(opened, table, direction, nodes, Limits.DEFAULT_VECTOR_CAPACITY);
  }

  /** Expands {@code nodes} in bound batches of at most {@code boundBatch} parents. */
  private Expansion expand(
      MidScaleFixtures.Opened opened,
      RelTable table,
      RelDirection direction,
      long[] nodes,
      int boundBatch) {
    long boundTableId = direction == RelDirection.FWD ? table.srcTableId() : table.dstTableId();
    List<Integer> projection = new ArrayList<>();
    for (int columnId = 0; columnId < table.columnCount(); columnId++) {
      projection.add(columnId);
    }
    long children = 0;
    long checksum = 0;
    long batches = 0;
    long maxBatch = 0;
    try (RelTableScanState scan =
            table.scan(
                opened.file().acquireReadSnapshot(), direction, projection, governor, scope);
        DataChunk bound = DataChunk.create(Limits.DEFAULT_VECTOR_CAPACITY, governor, scope);
        DataChunk out = DataChunk.create(Limits.DEFAULT_VECTOR_CAPACITY, governor, scope)) {
      ValueVector ids =
          ValueVector.allocate(
              VectorLayout.internalId(), bound.capacity(), bound.state(), governor, scope);
      bound.setVector(0, ids);
      for (int slot = 0; slot < projection.size(); slot++) {
        int columnId = projection.get(slot);
        VectorLayout layout =
            columnId < 2
                ? VectorLayout.internalId()
                : Column.layoutOf(
                    table.columnType(columnId),
                    table.tableName(),
                    columnId,
                    table.columnName(columnId));
        out.setVector(
            slot, ValueVector.allocate(layout, out.capacity(), out.state(), governor, scope));
      }
      for (int from = 0; from < nodes.length; from += boundBatch) {
        int count = Math.min(boundBatch, nodes.length - from);
        bound.reset(count);
        for (int i = 0; i < count; i++) {
          ids.setId(i, new InternalId(boundTableId, nodes[from + i]));
        }
        scan.init(ids);
        int produced;
        while ((produced = scan.next(out)) >= 0) {
          batches++;
          maxBatch = Math.max(maxBatch, produced);
          int[] parents = scan.servedParentPositions();
          long[] prefix = scan.prefixOffsets();
          VectorView neighbors = out.vector(0).view();
          for (int p = 0; p < parents.length; p++) {
            long boundOffset = nodes[from + parents[p]];
            for (long child = prefix[p]; child < prefix[p + 1]; child++) {
              checksum += MidScaleFixtures.mix(neighbors.offsetAt((int) child), boundOffset);
            }
          }
          children += produced;
        }
      }
    }
    return new Expansion(children, checksum, batches, maxBatch);
  }

  @SuppressWarnings("unchecked")
  private static long[] nodesOf(Map<String, Object> set) {
    if (set.containsKey("nodes")) {
      List<Object> listed = (List<Object>) set.get("nodes");
      long[] nodes = new long[listed.size()];
      for (int i = 0; i < nodes.length; i++) {
        nodes[i] = ((Number) listed.get(i)).longValue();
      }
      return nodes;
    }
    long first = MidScaleFixtures.longValue(set, "firstNode");
    long[] nodes = new long[(int) MidScaleFixtures.longValue(set, "nodeCount")];
    for (int i = 0; i < nodes.length; i++) {
      nodes[i] = first + i;
    }
    return nodes;
  }

  @Test
  @SuppressWarnings("unchecked")
  void everyDirectionMatchesTheRecordedFacts() {
    Map<String, Object> manifest = MidScaleFixtures.manifest();
    Map<String, Object> relationships = MidScaleFixtures.object(manifest, "relationships");
    Map<String, Object> nodeTables = MidScaleFixtures.object(manifest, "nodeTables");
    try (MidScaleFixtures.Opened opened = MidScaleFixtures.open()) {
      int hubsSpanningBatches = 0;
      for (String relName : relationships.keySet()) {
        RelTable table = opened.relTable(relName);
        assertEquals(List.of(RelDirection.FWD, RelDirection.BWD), table.storedDirections());
        assertTrue(table.columnCount() > 2, relName + " carries relationship properties");
        Map<String, Object> directions =
            MidScaleFixtures.object(relationships, relName, "directions");
        for (RelDirection direction : table.storedDirections()) {
          Map<String, Object> facts = MidScaleFixtures.object(directions, direction.lowerName());
          String where = relName + " " + direction;
          long boundRows =
              MidScaleFixtures.longValue(
                  MidScaleFixtures.object(nodeTables, (String) facts.get("boundTable")), "rows");
          assertTrue(
              table.directionData(direction).groups().size() >= 3,
              where + " spans several CSR node groups");

          long[] all = new long[(int) boundRows];
          for (int i = 0; i < all.length; i++) {
            all[i] = i;
          }
          Expansion whole = expand(opened, table, direction, all);
          assertEquals(MidScaleFixtures.longValue(facts, "children"), whole.children(), where);
          assertEquals(
              MidScaleFixtures.checksum(facts, "neighborChecksum"),
              whole.neighborChecksum(),
              where + " neighbor checksum");

          try (RelTableScanState counter =
              table.scan(
                  opened.file().acquireReadSnapshot(), direction, List.of(0), governor, scope)) {
            assertEquals(whole.children(), counter.count(0, boundRows), where + " count");
            long hub = MidScaleFixtures.longValue(facts, "hubNode");
            assertEquals(MidScaleFixtures.longValue(facts, "hubDegree"), counter.degree(hub));

            Map<String, Object> sets = MidScaleFixtures.object(facts, "boundSets");
            for (String setName : sets.keySet()) {
              Map<String, Object> set = MidScaleFixtures.object(sets, setName);
              long[] nodes = nodesOf(set);
              Expansion expansion = expand(opened, table, direction, nodes);
              String setWhere = where + " " + setName;
              assertEquals(
                  MidScaleFixtures.longValue(set, "children"), expansion.children(), setWhere);
              assertEquals(
                  MidScaleFixtures.checksum(set, "neighborChecksum"),
                  expansion.neighborChecksum(),
                  setWhere + " neighbor checksum");
              long degreeChecksum = 0;
              for (int i = 0; i < nodes.length; i++) {
                long degree = counter.degree(nodes[i]);
                degreeChecksum += MidScaleFixtures.mix(degree, nodes[i]);
                if (set.containsKey("degrees")) {
                  assertEquals(
                      ((Number) ((List<Object>) set.get("degrees")).get(i)).longValue(),
                      degree,
                      setWhere + " degree of " + nodes[i]);
                }
              }
              assertEquals(
                  MidScaleFixtures.checksum(set, "degreeChecksum"),
                  degreeChecksum,
                  setWhere + " degree checksum");
              if (setName.equals("hub") && expansion.children() > Limits.DEFAULT_VECTOR_CAPACITY) {
                assertTrue(expansion.batches() > 1, setWhere + " spans several batches");
                assertEquals(Limits.DEFAULT_VECTOR_CAPACITY, expansion.maxBatch());
                hubsSpanningBatches++;
              }
            }
          }
        }
      }
      assertTrue(hubsSpanningBatches >= 2, "hub lists longer than one batch in both relationships");
    }
  }

  @Test
  void stridedBoundBatchesSpanningSeveralHeaderWindowsMatchSingleParentExpansion() {
    // Every second node: each 2,048-parent bound batch spans 4,095 node offsets, so the dense
    // header path decodes two windows per batch and maps parents into both.
    long[] strided = new long[2 * Limits.DEFAULT_VECTOR_CAPACITY];
    for (int i = 0; i < strided.length; i++) {
      strided[i] = 2L * i;
    }
    try (MidScaleFixtures.Opened opened = MidScaleFixtures.open()) {
      RelTable knows = opened.relTable("KNOWS");
      for (RelDirection direction : new RelDirection[] {RelDirection.FWD, RelDirection.BWD}) {
        Expansion batched = expand(opened, knows, direction, strided);
        Expansion single = expand(opened, knows, direction, strided, 1);
        assertTrue(batched.children() > 0, direction.lowerName());
        assertEquals(single.children(), batched.children(), direction.lowerName());
        assertEquals(single.neighborChecksum(), batched.neighborChecksum(), direction.lowerName());
      }
    }
  }

  /**
   * One-node bound batches of one CSR node group share one expansion window. Later nodes read no
   * page the window holds again, and the window's pins return to the page cache at a node-group
   * change, after {@link RelTableScanState#WINDOW_BATCHES} batches, on a failure, and on close.
   */
  @Test
  void consecutiveBoundNodesShareAnExpansionWindowUntilItsBounds() {
    try (MidScaleFixtures.Opened opened = MidScaleFixtures.open()) {
      RelTable knows = opened.relTable("KNOWS");
      long boundTableId = knows.srcTableId();
      try (RelTableScanState scan =
              knows.scan(
                  opened.file().acquireReadSnapshot(),
                  RelDirection.FWD,
                  List.of(0, 1, 2),
                  governor,
                  scope);
          DataChunk bound = DataChunk.create(Limits.DEFAULT_VECTOR_CAPACITY, governor, scope);
          DataChunk out = DataChunk.create(Limits.DEFAULT_VECTOR_CAPACITY, governor, scope)) {
        ValueVector ids =
            ValueVector.allocate(
                VectorLayout.internalId(), bound.capacity(), bound.state(), governor, scope);
        bound.setVector(0, ids);
        for (int slot = 0; slot < 3; slot++) {
          VectorLayout layout =
              slot < 2
                  ? VectorLayout.internalId()
                  : Column.layoutOf(knows.columnType(2), "KNOWS", 2, knows.columnName(2));
          out.setVector(
              slot, ValueVector.allocate(layout, out.capacity(), out.state(), governor, scope));
        }
        java.util.function.LongConsumer expandOne =
            node -> {
              bound.reset(1);
              ids.setId(0, new InternalId(boundTableId, node));
              scan.init(ids);
              while (scan.next(out) >= 0) {
                // drain
              }
            };
        expandOne.accept(20_000);
        long pins = opened.cache().status().outstandingPins();
        assertTrue(pins > 0, "the window holds the first node's pages");
        long read = scan.metrics().pagesRead();
        expandOne.accept(20_001);
        assertEquals(read, scan.metrics().pagesRead(), "the next node reads no page again");
        assertTrue(opened.cache().status().outstandingPins() <= scan.frames().capacity());
        // A node of the next CSR node group ends the window before it pins its own pages.
        long nextGroup = NativeFormat.NODE_GROUP_SIZE + 20_000L;
        bound.reset(1);
        ids.setId(0, new InternalId(boundTableId, nextGroup));
        scan.init(ids);
        assertEquals(0, opened.cache().status().outstandingPins(), "a group change ends it");
        while (scan.next(out) >= 0) {
          // drain
        }
        // The window ends after its batch bound, at the latest.
        int published = 0;
        for (long node = 20_000; published < 2 * RelTableScanState.WINDOW_BATCHES; node++) {
          bound.reset(1);
          ids.setId(0, new InternalId(boundTableId, node));
          scan.init(ids);
          while (scan.next(out) >= 0) {
            published++;
            if (published == RelTableScanState.WINDOW_BATCHES) {
              assertEquals(
                  0, opened.cache().status().outstandingPins(), "the 64th batch ends the window");
            }
          }
        }
        // A failing init ends the window.
        bound.reset(1);
        ids.setId(0, new InternalId(boundTableId + 1000, 0));
        assertThrows(FormatException.class, () -> scan.init(ids));
        assertEquals(0, opened.cache().status().outstandingPins(), "a failure ends it");
        expandOne.accept(20_000);
        assertTrue(opened.cache().status().outstandingPins() > 0);
      }
      assertEquals(0, opened.cache().status().outstandingPins(), "close ends it");
    }
  }
}
