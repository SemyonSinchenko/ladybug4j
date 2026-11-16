package io.github.semyonsinchenko.ladybug4j.main.planner;

import io.github.semyonsinchenko.ladybug4j.common.compat.InternalId;
import io.github.semyonsinchenko.ladybug4j.common.contract.Limits;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.support.UnsupportedFeatureException;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.common.vector.PackedChildSlices;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.processor.testing.RowReferenceEvaluator;
import io.github.semyonsinchenko.ladybug4j.storage.NodeTable;
import io.github.semyonsinchenko.ladybug4j.storage.NodeTableScanState;
import io.github.semyonsinchenko.ladybug4j.storage.ReadSnapshot;
import io.github.semyonsinchenko.ladybug4j.storage.RelDirection;
import io.github.semyonsinchenko.ladybug4j.storage.RelGroup;
import io.github.semyonsinchenko.ladybug4j.storage.RelTable;
import io.github.semyonsinchenko.ladybug4j.storage.RelTableScanState;
import java.lang.foreign.ValueLayout;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Builds the reference interpreter's {@link InMemoryGraph} from an opened native database through
 * the stage-07 node scans and stage-09 CSR scans only, with no stage-19 code: every node row by
 * offset with its decodable properties, and every forward edge with its relationship ID and
 * decodable properties. Columns whose stored type the storage decoders do not support (for example
 * {@code UUID}) are left out; a fragment reading one fails in both engines.
 */
public final class StorageGraphLoader {

  private StorageGraphLoader() {}

  /** Loads every node table and relationship group of the opened database. */
  public static InMemoryGraph load(
      io.github.semyonsinchenko.ladybug4j.catalog.Catalog catalog,
      Map<Long, NodeTable> nodeTables,
      Map<Long, RelGroup> relGroups,
      ReadSnapshot snapshot,
      MemoryGovernor governor) {
    InMemoryGraph graph = new InMemoryGraph(catalog);
    try (MemoryScope scope = MemoryScope.create("reference-graph", ScopeRole.QUERY)) {
      for (NodeTable table : nodeTables.values()) {
        graph.nodes.put(table.tableId(), nodeRows(table, snapshot, governor, scope));
      }
      for (RelGroup group : relGroups.values()) {
        List<InMemoryGraph.Edge> edges = new ArrayList<>();
        for (RelTable table : group.tables()) {
          edges.addAll(edges(table, nodeTables.get(table.srcTableId()), snapshot, governor, scope));
        }
        graph.edges.put(group.groupId(), edges);
      }
    }
    return graph;
  }

  private static List<Map<String, Object>> nodeRows(
      NodeTable table, ReadSnapshot snapshot, MemoryGovernor governor, MemoryScope scope) {
    List<Map<String, Object>> rows = new ArrayList<>();
    for (int i = 0; i < table.cardinality(); i++) {
      rows.add(new HashMap<>());
    }
    for (int column = 0; column < table.columnCount(); column++) {
      try (NodeTableScanState scan =
              table.scan(
                  snapshot, List.of(NodeTable.INTERNAL_ID_COLUMN_ID, column), governor, scope);
          DataChunk chunk = chunkFor(scan.vectorLayouts(), governor, scope)) {
        while (scan.next(chunk)) {
          ValueVector ids = chunk.vector(0);
          ValueVector values = chunk.vector(1);
          for (int row = 0; row < chunk.rowCount(); row++) {
            rows.get((int) ids.offsetAt(row)).put(table.columnName(column), value(values, row));
          }
        }
      } catch (UnsupportedFeatureException undecodable) {
        // The storage decoders do not read this column type; the reference leaves it out.
      }
    }
    return rows;
  }

  private static List<InMemoryGraph.Edge> edges(
      RelTable table,
      NodeTable source,
      ReadSnapshot snapshot,
      MemoryGovernor governor,
      MemoryScope scope) {
    List<Integer> columns = new ArrayList<>();
    columns.add(0);
    columns.add(1);
    List<Integer> properties = new ArrayList<>();
    for (int column = 2; column < table.columnCount(); column++) {
      try (RelTableScanState probe =
          table.scan(snapshot, RelDirection.FWD, List.of(0, column), null, null, governor, scope)) {
        probe.vectorLayouts();
        columns.add(column);
        properties.add(column);
      } catch (UnsupportedFeatureException undecodable) {
        // Left out, as for node columns.
      }
    }
    List<InMemoryGraph.Edge> edges = new ArrayList<>();
    try (RelTableScanState scan =
            table.scan(snapshot, RelDirection.FWD, columns, null, null, governor, scope);
        DataChunk bound = DataChunk.create(Limits.DEFAULT_VECTOR_CAPACITY, governor, scope);
        DataChunk output = chunkFor(scan.vectorLayouts(), governor, scope)) {
      ValueVector boundIds =
          ValueVector.allocate(
              VectorLayout.internalId(), bound.capacity(), bound.state(), governor, scope);
      bound.setVector(0, boundIds);
      for (long start = 0; start < source.cardinality(); start += bound.capacity()) {
        int count = (int) Math.min(bound.capacity(), source.cardinality() - start);
        bound.reset(count);
        for (int i = 0; i < count; i++) {
          boundIds.setId(i, new InternalId(source.tableId(), start + i));
        }
        scan.init(boundIds);
        while (scan.next(output) > 0) {
          PackedChildSlices slices = output.state().packedSlices();
          for (int parent = 0; parent < slices.parentCount(); parent++) {
            InternalId src = boundIds.getId(slices.parentPosition(parent));
            long first = slices.parentChildStart(parent);
            long children = slices.parentChildCount(parent);
            for (long child = first; child < first + children; child++) {
              int row = (int) child;
              Map<String, Object> values = new HashMap<>();
              for (int p = 0; p < properties.size(); p++) {
                values.put(table.columnName(properties.get(p)), value(output.vector(2 + p), row));
              }
              edges.add(
                  new InMemoryGraph.Edge(
                      src, output.vector(0).getId(row), output.vector(1).getId(row), values));
            }
          }
        }
      }
    }
    return edges;
  }

  private static DataChunk chunkFor(
      List<VectorLayout> layouts, MemoryGovernor governor, MemoryScope scope) {
    DataChunk chunk = DataChunk.create(Limits.DEFAULT_VECTOR_CAPACITY, governor, scope);
    for (int slot = 0; slot < layouts.size(); slot++) {
      chunk.setVector(
          slot,
          ValueVector.allocate(
              layouts.get(slot), chunk.capacity(), chunk.state(), governor, scope));
    }
    return chunk;
  }

  private static Object value(ValueVector vector, int row) {
    if (vector.isNull(row)) {
      return null;
    }
    VectorLayout layout = vector.layout();
    return switch (layout.form()) {
      case INTERNAL_ID -> vector.getId(row);
      case BOOLEAN -> vector.getBoolean(row);
      case UTF8 ->
          new RowReferenceEvaluator.Str(vector.utf8Bytes(row).toArray(ValueLayout.JAVA_BYTE));
      case FIXED_WIDTH ->
          layout.byteWidth() == 4
              ? new RowReferenceEvaluator.Date(vector.getInt(row))
              : (Object) vector.getLong(row);
      case LIST, FIXED_LIST, STRUCT, DENSE_UNION, UNSUPPORTED ->
          throw new IllegalStateException("unsupported layout");
    };
  }
}
