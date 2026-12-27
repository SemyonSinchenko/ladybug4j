package io.github.semyonsinchenko.ladybug4j.storage;

import static io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog.property;

import io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog;
import io.github.semyonsinchenko.ladybug4j.common.contract.Limits;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorView;
import io.github.semyonsinchenko.ladybug4j.storage.model.RelDirection;
import io.github.semyonsinchenko.ladybug4j.storage.model.ScanMetrics;
import io.github.semyonsinchenko.ladybug4j.storage.model.ScanRowFilter;
import io.github.semyonsinchenko.ladybug4j.storage.model.TemporalAdjacencyBounds;
import io.github.semyonsinchenko.ladybug4j.storage.spi.ReadSnapshot;
import io.github.semyonsinchenko.ladybug4j.storage.spi.RelTableScan;
import io.github.semyonsinchenko.ladybug4j.storage.spi.RelTableSource;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

/**
 * Shared data and drivers of the temporal adjacency tests: an in-memory relationship table with one
 * column per supported type, ties, nulls, parallel and deleted edges, empty lists and a hub longer
 * than two batches; an owned window predicate as a scan row filter; and a driver that turns a whole
 * extend into comparable rows.
 */
final class TemporalAdjacencyFixtures {

  /** Nodes of the in-memory table; node 3 has no edge, node 1 is the hub. */
  static final int NODES = 40;

  /** Edges of the hub node 1: more than two batches. */
  static final int HUB_EDGES = 5_000;

  /** The in-memory property columns, in catalog order from column 2. */
  static final int TS = 2;

  static final int DAY = 3;
  static final int SMALL = 4;
  static final int WEIGHT = 5;
  static final int NOTE = 6;
  static final int TS_MS = 7;

  private TemporalAdjacencyFixtures() {}

  /**
   * The in-memory table {@code E} stored in both directions: per edge a TIMESTAMP {@code ts} with
   * ties and nulls, a DATE {@code day}, an INT32 {@code small} with negatives, an INT64 {@code w}
   * equal on parallel edges, a STRING {@code note}, and a TIMESTAMP_MS {@code tsms}. Every 23rd
   * edge is deleted.
   */
  static InMemoryTables tables() {
    TestCatalog schema =
        new TestCatalog()
            .node("N", "id", property("id", LogicalTypeId.INT64))
            .rel(
                "E",
                "N",
                "N",
                TestCatalog.StoredDirections.BOTH,
                TestCatalog.Multiplicity.MANY,
                TestCatalog.Multiplicity.MANY,
                property("ts", LogicalTypeId.TIMESTAMP),
                property("day", LogicalTypeId.DATE),
                property("small", LogicalTypeId.INT32),
                property("w", LogicalTypeId.INT64),
                property("note", LogicalTypeId.STRING),
                property("tsms", LogicalTypeId.TIMESTAMP_MS));
    Object[] ids = new Object[NODES];
    for (int i = 0; i < NODES; i++) {
      ids[i] = (long) i;
    }
    InMemoryTables.Builder builder = InMemoryTables.builder(schema).column("N", "id", ids);
    int edge = 0;
    for (int i = 0; i < HUB_EDGES; i++) {
      addEdge(builder, 1, (i * 7) % NODES, edge++);
    }
    for (int src = 0; src < NODES; src++) {
      if (src == 1 || src == 3) {
        continue;
      }
      int degree = (src * 5) % 11;
      for (int k = 0; k < degree; k++) {
        int dst = (src + k * 3) % NODES;
        addEdge(builder, src, dst, edge++);
        if (k % 4 == 0) {
          // A parallel edge to the same neighbor with an equal value.
          addEdge(builder, src, dst, edge - 1);
          edge++;
        }
      }
    }
    int[] deleted = new int[edge / 23 + 1];
    int count = 0;
    for (int e = 0; e < edge; e += 23) {
      deleted[count++] = e;
    }
    builder.deletedEdges("E", java.util.Arrays.copyOf(deleted, count));
    return builder.build();
  }

  /** Adds one edge whose values derive from {@code seed}; equal seeds give equal values. */
  private static void addEdge(InMemoryTables.Builder builder, int src, int dst, int seed) {
    Long ts = seed % 17 == 5 ? null : 1_000_000L + (seed * 7919L) % 1000;
    LocalDate day = seed % 13 == 4 ? null : LocalDate.ofEpochDay(19_000 + (seed * 31L) % 200);
    Integer small = seed % 19 == 2 ? null : (seed * 13) % 500 - 250;
    Long w = (long) (seed % 50);
    Long tsms = seed % 11 == 7 ? null : 1_700_000_000_000L - (seed * 104_729L) % 100_000;
    builder.edge("E", src, dst, ts, day, small, w, "n" + seed, tsms);
  }

  /** The bound nodes every in-memory differential extends: all nodes, some twice. */
  static long[] allNodes() {
    long[] nodes = new long[NODES + 3];
    for (int i = 0; i < NODES; i++) {
      nodes[i] = i;
    }
    nodes[NODES] = 1;
    nodes[NODES + 1] = 7;
    nodes[NODES + 2] = 3;
    return nodes;
  }

  /**
   * Keeps rows whose value in {@code slot} (a fixed-width column of {@code width} bytes) is
   * non-null and inside {@code bounds}: the owned window predicate. With {@code evenIds}, a second
   * stage keeps the rows whose relationship ID (slot 1) has an even offset, standing for another
   * owned predicate.
   */
  record WindowFilter(int slot, int width, TemporalAdjacencyBounds bounds, boolean evenIds)
      implements ScanRowFilter {

    @Override
    public boolean active() {
      return true;
    }

    @Override
    public int stages() {
      return evenIds ? 2 : 1;
    }

    @Override
    public boolean reads(int stage, int slot) {
      return stage == 0 ? slot == this.slot : slot == 1;
    }

    @Override
    public boolean reads(int slot) {
      return slot == this.slot || (evenIds && slot == 1);
    }

    @Override
    public int filter(int stage, DataChunk output, int count, int[] kept) {
      int passing = 0;
      if (stage == 1) {
        VectorView ids = output.vector(1).view();
        for (int row = 0; row < count; row++) {
          if ((ids.offsetAt(row) & 1) == 0) {
            kept[passing++] = row;
          }
        }
        return passing;
      }
      VectorView view = output.vector(slot).view();
      for (int row = 0; row < count; row++) {
        if (view.mayHaveNulls() && !view.isValid(row)) {
          continue;
        }
        long value = width == 8 ? view.getLong(row) : view.getInt(row);
        if (bounds.contains(value)) {
          kept[passing++] = row;
        }
      }
      return passing;
    }
  }

  /**
   * Every row of an extend of {@code nodes} as {@code "parent|values..."}, in emission order, with
   * every batch's packed descriptor checked against its rows; the scan's counters are added to
   * {@code metrics}.
   */
  static List<String> extend(
      RelTableSource source,
      ReadSnapshot snapshot,
      RelDirection direction,
      List<Integer> columns,
      ScanRowFilter filter,
      TemporalAdjacencyWindow window,
      long[] nodes,
      MemoryGovernor governor,
      MemoryScope scope,
      ScanMetrics metrics) {
    List<String> rows = new ArrayList<>();
    long boundTable = direction.boundTableId(source.srcTableId(), source.dstTableId());
    try (RelTableScan scan =
            source.scan(
                snapshot,
                direction,
                columns,
                null,
                filter,
                window,
                new GovernedMemory(governor, scope));
        DataChunk bound = DataChunk.create(Limits.DEFAULT_VECTOR_CAPACITY, governor, scope);
        DataChunk out = DataChunk.create(Limits.DEFAULT_VECTOR_CAPACITY, governor, scope)) {
      ValueVector ids =
          ValueVector.allocate(
              VectorLayout.internalId(), bound.capacity(), bound.state(), governor, scope);
      bound.setVector(0, ids);
      List<VectorLayout> layouts = scan.vectorLayouts();
      for (int slot = 0; slot < layouts.size(); slot++) {
        out.setVector(
            slot,
            ValueVector.allocate(layouts.get(slot), out.capacity(), out.state(), governor, scope));
      }
      for (int from = 0; from < nodes.length; from += bound.capacity()) {
        int count = Math.min(bound.capacity(), nodes.length - from);
        bound.reset(count);
        VectorView view = ids.openWriteView(0, count);
        for (int i = 0; i < count; i++) {
          view.setId(i, boundTable, nodes[from + i]);
        }
        bound.selectAll(count);
        ids.setBaseAndCount(0, count);
        scan.init(ids);
        int children;
        while ((children = scan.next(out)) >= 0) {
          if (children != out.rowCount()) {
            throw new AssertionError(children + " children but " + out.rowCount() + " rows");
          }
          List<List<Object>> values = InMemoryReads.rows(out);
          for (int parent = 0; parent < scan.servedParentCount(); parent++) {
            int start = (int) scan.prefixOffsetAt(parent);
            int end = (int) scan.prefixOffsetAt(parent + 1);
            if (end <= start) {
              throw new AssertionError("served parent " + parent + " without children");
            }
            long node = nodes[from + scan.servedParentAt(parent)];
            for (int row = start; row < end; row++) {
              rows.add(node + "|" + values.get(row));
            }
          }
        }
      }
      metrics.accumulate(scan.metrics());
    }
    return rows;
  }

  /** The column width of a supported property of {@code source}. */
  static int width(RelTableSource source, int column) {
    return TemporalAdjacencyStore.valueWidth(source.columnType(column));
  }
}
