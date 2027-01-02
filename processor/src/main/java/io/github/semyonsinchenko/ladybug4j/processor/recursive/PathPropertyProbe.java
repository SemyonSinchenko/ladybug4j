package io.github.semyonsinchenko.ladybug4j.processor.recursive;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.NativeLayouts;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorView;
import io.github.semyonsinchenko.ladybug4j.common.vector.internal.HeapScratch;
import io.github.semyonsinchenko.ladybug4j.expression.DataPos;
import io.github.semyonsinchenko.ladybug4j.function.kernel.HashDefinitions;
import io.github.semyonsinchenko.ladybug4j.function.kernel.NestedKernels;
import io.github.semyonsinchenko.ladybug4j.function.row.NestedValues;
import io.github.semyonsinchenko.ladybug4j.function.row.ValueForm;
import io.github.semyonsinchenko.ladybug4j.processor.OperatorLocalState;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalOperator;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalOperatorType;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalPlan;
import io.github.semyonsinchenko.ladybug4j.processor.QueryProfile;
import io.github.semyonsinchenko.ladybug4j.processor.SelectionEdits;
import io.github.semyonsinchenko.ladybug4j.processor.StreamingState;
import io.github.semyonsinchenko.ladybug4j.processor.WorkerContext;
import io.github.semyonsinchenko.ladybug4j.processor.join.HashJoinBuild;
import io.github.semyonsinchenko.ladybug4j.processor.join.HashTable;
import io.github.semyonsinchenko.ladybug4j.processor.result.RowBuffer;
import io.github.semyonsinchenko.ladybug4j.processor.scan.TableColumnGather;
import java.lang.foreign.MemorySegment;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * The path-property probe: native {@code PathPropertyProbe} ({@code
 * src/processor/operator/path_property_probe.cpp}) with path tracking. Above the factorized-table
 * scan of a path-tracking recursive extend, it writes each row's recursive relationship value: a
 * {@code RECURSIVE_REL} struct whose {@code _NODES} list holds the intermediate nodes and whose
 * {@code _RELS} list holds the relationships, in pattern order.
 *
 * <p>Per element: {@code _ID} is the extend's element ID; {@code _LABEL} is the table's label (a
 * relationship's group name), looked up in constant lists indexed by table ID; {@code _SRC} and
 * {@code _DST} are the stored endpoints, where relationship {@code i} joins walk nodes {@code i-1}
 * and {@code i}, walk node 0 being the pattern's left endpoint and the last its right endpoint;
 * every property comes from the element's row in its build side, an ID-keyed {@link HashJoinBuild}
 * table whose pipeline finished before this operator's started. An element without a build row is
 * an invariant failure, as native's probe; the batch is then not published.
 *
 * <p>Lifetime: immutable prototype ({@code IMMUTABLE_PLAN}); the result vector and the element
 * scratch are worker-local, reused across batches, and grow geometrically.
 */
public final class PathPropertyProbe implements PhysicalOperator {

  /** One element value's layout facts. */
  public record ElementSpec(
      int idField, int labelField, int[] payloadColumns, long[] labelTables, byte[][] labels) {}

  private final int id;
  private final PhysicalOperator input;
  private final HashJoinBuild nodeBuild;
  private final HashJoinBuild relBuild;
  private final PhysicalOperator pathMask;
  private final DataPos bound;
  private final DataPos nbr;
  private final DataPos nodeIds;
  private final DataPos relIds;
  private final DataPos output;
  private final VectorLayout outputLayout;
  private final boolean fromLeft;
  private final boolean forwardRel;
  private final int relSourceColumn;
  private final ElementSpec nodes;
  private final ElementSpec rels;
  private final String relName;
  private final int[] outputScope;
  private final int hash;

  /**
   * @param nodeBuild the node build side, or {@code null} when the node value has no property
   * @param relBuild the relationship build side, or {@code null} when it has no property
   * @param fromLeft whether {@code bound} is the pattern's left endpoint
   * @param forwardRel whether a relationship's stored source is its left walk node; ignored with a
   *     {@code relSourceColumn}
   * @param relSourceColumn of an undirected pattern, the relationship build side's payload column
   *     holding each relationship's stored source node ID, else {@code -1}: a hop whose left walk
   *     node is not that source is stored right to left, as native's per-hop direction says
   * @param nodes the node element facts: field indices, payload column per field ({@code -1} for a
   *     base field), and the label of each node table ID
   * @param rels the relationship element facts, labels by relationship table ID
   * @param pathMask the semi masker ending the pipeline that fills the build scans' path mask from
   *     a second scan of the extend's result, or {@code null} without a path mask
   */
  public PathPropertyProbe(
      int id,
      PhysicalOperator input,
      HashJoinBuild nodeBuild,
      HashJoinBuild relBuild,
      PhysicalOperator pathMask,
      DataPos bound,
      DataPos nbr,
      DataPos nodeIds,
      DataPos relIds,
      DataPos output,
      VectorLayout outputLayout,
      boolean fromLeft,
      boolean forwardRel,
      int relSourceColumn,
      ElementSpec nodes,
      ElementSpec rels,
      String relName,
      int[] outputScope) {
    if (relSourceColumn >= 0 && relBuild == null) {
      throw new IllegalArgumentException(
          "path-property probe " + id + " orients hops without a relationship build side");
    }
    this.id = id;
    this.input = input;
    this.nodeBuild = nodeBuild;
    this.relBuild = relBuild;
    this.pathMask = pathMask;
    this.bound = bound;
    this.nbr = nbr;
    this.nodeIds = nodeIds;
    this.relIds = relIds;
    this.output = output;
    this.outputLayout = outputLayout;
    this.fromLeft = fromLeft;
    this.forwardRel = forwardRel;
    this.relSourceColumn = relSourceColumn;
    this.nodes = nodes;
    this.rels = rels;
    this.relName = relName;
    this.outputScope = outputScope.clone();
    this.hash = 31 * id + PhysicalOperatorType.PATH_PROPERTY_PROBE.stableCode();
  }

  @Override
  public int id() {
    return id;
  }

  @Override
  public int[] sharedStateReads() {
    if (nodeBuild != null && relBuild != null) {
      return new int[] {nodeBuild.id(), relBuild.id()};
    }
    if (nodeBuild != null) {
      return new int[] {nodeBuild.id()};
    }
    return relBuild != null ? new int[] {relBuild.id()} : new int[0];
  }

  @Override
  public PhysicalOperatorType type() {
    return PhysicalOperatorType.PATH_PROPERTY_PROBE;
  }

  /** The node and relationship builds, those present. */
  public List<HashJoinBuild> builds() {
    List<HashJoinBuild> builds = new ArrayList<>();
    if (nodeBuild != null) {
      builds.add(nodeBuild);
    }
    if (relBuild != null) {
      builds.add(relBuild);
    }
    return builds;
  }

  /**
   * The input first, then each build sink, then the path masker, whose pipelines are dependencies;
   * the build pipelines also depend on the path masker's through their masked scans.
   */
  @Override
  public List<PhysicalOperator> children() {
    List<PhysicalOperator> children = new ArrayList<>(4);
    children.add(input);
    if (nodeBuild != null) {
      children.add(nodeBuild);
    }
    if (relBuild != null) {
      children.add(relBuild);
    }
    if (pathMask != null) {
      children.add(pathMask);
    }
    return List.copyOf(children);
  }

  @Override
  public OperatorLocalState createLocalState(WorkerContext worker, OperatorLocalState child) {
    return new ProbeState(worker, child, table(worker, nodeBuild), table(worker, relBuild));
  }

  private HashTable table(WorkerContext worker, HashJoinBuild build) {
    if (build == null) {
      return null;
    }
    // A spilled build is read back whole before this pipeline starts.
    HashTable table = ((HashTable) worker.execution().sharedState(build.id())).probeTable();
    if (!table.isFinalized()) {
      throw new IllegalStateException(
          "path-property probe " + id + " started before build " + build.id() + " was finalized");
    }
    table.requireProbeKeys(Collections.nCopies(1, LogicalType.INTERNAL_ID));
    return table;
  }

  @Override
  public String describe() {
    return relName
        + " ids="
        + PhysicalPlan.positions(List.of(nodeIds, relIds))
        + " -> "
        + PhysicalPlan.positions(List.of(output))
        + (nodeBuild == null ? "" : " nodeBuild=#" + nodeBuild.id())
        + (relBuild == null ? "" : " relBuild=#" + relBuild.id())
        + (fromLeft ? "" : " reversed");
  }

  @Override
  public int hashCode() {
    return hash;
  }

  @Override
  public boolean equals(Object other) {
    return this == other;
  }

  /** The no-match outcome of a build-side lookup. */
  private static long lookup(HashTable table, long tableId, long offset) {
    return switch (table.variant()) {
      case EMPTY -> HashTable.NO_ENTRY;
      case DIRECT -> table.directEntry(tableId, offset);
      case CHAINED -> {
        long hashValue = HashDefinitions.hashInternalId(tableId, offset);
        for (long row = table.first(hashValue); row >= 0; row = table.next(row)) {
          if (table.hash(row) == hashValue
              && table.keyOffset(0, row) == offset
              && table.keyTableId(0, row) == tableId) {
            yield row;
          }
        }
        yield HashTable.NO_ENTRY;
      }
      case RUNS -> throw new IllegalStateException("a path build side has no runs table");
    };
  }

  /** The worker-local probe over the input batch. */
  private final class ProbeState extends StreamingState {

    private final OperatorLocalState input;
    private final HashTable nodeTable;
    private final HashTable relTable;
    private final DataChunk inputChunk;
    private final ValueVector result;
    private final MemoryMetrics metrics;
    private final ValueForm[] nodeForms;
    private final ValueForm[] relForms;
    // The _SRC field's form, gathered from the source payload of an undirected pattern; or null.
    private final ValueForm sourceForm;
    private final NestedValues nodeCopies;
    private final NestedValues relCopies;
    private final MemorySegment[] nodeLabels;
    private final MemorySegment[] relLabels;
    private final DataChunk[] chunks;
    private long[] refs = new long[0];
    private int[] positions = new int[0];

    ProbeState(
        WorkerContext worker, OperatorLocalState input, HashTable nodeTable, HashTable relTable) {
      super(id, worker);
      this.input = input;
      this.nodeTable = nodeTable;
      this.relTable = relTable;
      this.metrics = worker.governor().metrics();
      this.inputChunk = worker.chunk(nodeIds.chunkPosition());
      this.chunks = worker.chunks().toArray(DataChunk[]::new);
      DataChunk outputChunk = worker.chunk(output.chunkPosition());
      VectorLayout nodeLayout = outputLayout.child(0).child(0);
      VectorLayout relLayout = outputLayout.child(1).child(0);
      this.nodeForms = forms(nodeLayout, nodes);
      this.relForms = forms(relLayout, rels);
      this.sourceForm = relSourceColumn >= 0 ? ValueForm.of(relLayout.child(0)) : null;
      ValueVector installed = null;
      NestedValues nodeValues = null;
      NestedValues relValues = null;
      try {
        nodeValues = new NestedValues(nodeLayout, worker.governor());
        relValues = new NestedValues(relLayout, worker.governor());
        installed =
            ValueVector.allocate(
                outputLayout,
                outputChunk.capacity(),
                outputChunk.state(),
                worker.governor(),
                worker.scope());
        outputChunk.setVector(output.vectorPosition(), installed);
      } catch (RuntimeException | Error failure) {
        if (installed != null) {
          installed.close();
        }
        if (relValues != null) {
          relValues.close();
        }
        if (nodeValues != null) {
          nodeValues.close();
        }
        throw failure;
      }
      this.result = installed;
      this.nodeCopies = nodeValues;
      this.relCopies = relValues;
      this.nodeLabels = segments(nodes.labels());
      this.relLabels = segments(rels.labels());
    }

    /** One constant heap segment per label, built once so a label write allocates nothing. */
    private static MemorySegment[] segments(byte[][] labels) {
      MemorySegment[] segments = new MemorySegment[labels.length];
      for (int i = 0; i < labels.length; i++) {
        segments[i] = MemorySegment.ofArray(labels[i]);
      }
      return segments;
    }

    private static ValueForm[] forms(VectorLayout element, ElementSpec spec) {
      ValueForm[] forms = new ValueForm[element.childCount()];
      for (int f = 0; f < forms.length; f++) {
        if (spec.payloadColumns()[f] >= 0) {
          forms[f] = ValueForm.of(element.child(f));
        }
      }
      return forms;
    }

    @Override
    public boolean next() {
      if (!input.getNextTuple()) {
        return false;
      }
      // The scanned rows: every element list row the extend's scan published.
      int window = inputChunk.vector(nodeIds.vectorPosition()).count();
      try {
        probe(window);
      } catch (RuntimeException | Error failure) {
        result.setBaseAndCount(0, 0);
        throw failure;
      }
      profile.add(
          QueryProfile.Metric.OUTPUT_ROWS,
          id,
          SelectionEdits.tupleCount(chunks, outputScope, worker.resultSet().multiplicity()));
      return true;
    }

    private void probe(int window) {
      ValueVector nodeIdVector = inputChunk.vector(nodeIds.vectorPosition());
      ValueVector relIdVector = inputChunk.vector(relIds.vectorPosition());
      VectorView nodeLists = nodeIdVector.view();
      VectorView relLists = relIdVector.view();
      VectorView boundIds =
          worker.chunk(bound.chunkPosition()).vector(bound.vectorPosition()).view();
      VectorView nbrIds = worker.chunk(nbr.chunkPosition()).vector(nbr.vectorPosition()).view();
      result.resetForReuse();
      result.setBaseAndCount(0, window);
      int nodeCount = window == 0 ? 0 : nodeLists.listEnd(window - 1) - nodeLists.listStart(0);
      int relCount = window == 0 ? 0 : relLists.listEnd(window - 1) - relLists.listStart(0);
      writeNodes(nodeLists, window, nodeCount);
      writeRels(relLists, nodeLists, boundIds, nbrIds, window, relCount);
    }

    /** Offsets of {@code lists} rows {@code [0, window)} rebased to element row 0. */
    private void writeOffsets(ValueVector outLists, VectorView inLists, int window) {
      VectorView offsets = outLists.openWriteView(0, window);
      int first = window == 0 ? 0 : inLists.listStart(0);
      offsets.setListOffset(0, 0);
      for (int row = 0; row < window; row++) {
        offsets.setListOffset(row + 1, inLists.listEnd(row) - first);
      }
      outLists.setBaseAndCount(0, window);
    }

    private void writeNodes(VectorView inLists, int window, int count) {
      ValueVector lists = result.child(0);
      lists.ensureChildCapacity(0, Math.max(count, 1));
      writeOffsets(lists, inLists, window);
      ValueVector elements = lists.child(0);
      elements.setBaseAndCount(0, count);
      VectorView ids = inLists.child(0);
      int first = window == 0 ? 0 : inLists.listStart(0);
      VectorView idOut = elements.child(nodes.idField()).openWriteView(0, count);
      for (int e = 0; e < count; e++) {
        idOut.setId(e, ids.tableIdAt(first + e), ids.offsetAt(first + e));
      }
      elements.child(nodes.idField()).setBaseAndCount(0, count);
      writeLabels(elements.child(nodes.labelField()), ids, first, count, nodes);
      gatherProperties(
          elements, ids, first, count, nodeTable, nodes, nodeForms, nodeCopies, "node", true);
    }

    private void writeRels(
        VectorView inLists,
        VectorView nodeLists,
        VectorView boundIds,
        VectorView nbrIds,
        int window,
        int count) {
      ValueVector lists = result.child(1);
      lists.ensureChildCapacity(0, Math.max(count, 1));
      writeOffsets(lists, inLists, window);
      ValueVector elements = lists.child(0);
      elements.setBaseAndCount(0, count);
      VectorView ids = inLists.child(0);
      VectorView nodeElementIds = nodeLists.child(0);
      int first = window == 0 ? 0 : inLists.listStart(0);
      boolean oriented = relSourceColumn >= 0;
      if (oriented) {
        resolveRows(ids, first, count, relTable, "rel");
        gatherColumn(elements.child(0), sourceForm, relSourceColumn, relTable, count);
      }
      VectorView sources = oriented ? elements.child(0).view() : null;
      VectorView idOut = elements.child(rels.idField()).openWriteView(0, count);
      VectorView srcOut = oriented ? null : elements.child(0).openWriteView(0, count);
      VectorView dstOut = elements.child(1).openWriteView(0, count);
      for (int row = 0; row < window; row++) {
        int start = inLists.listStart(row);
        int hops = inLists.listEnd(row) - start;
        if (hops == 0) {
          continue;
        }
        int nodeStart = nodeLists.listStart(row);
        long leftTable = fromLeft ? boundIds.tableIdAt(row) : nbrIds.tableIdAt(row);
        long leftOffset = fromLeft ? boundIds.offsetAt(row) : nbrIds.offsetAt(row);
        long rightTable = fromLeft ? nbrIds.tableIdAt(row) : boundIds.tableIdAt(row);
        long rightOffset = fromLeft ? nbrIds.offsetAt(row) : boundIds.offsetAt(row);
        for (int k = 0; k < hops; k++) {
          int e = start - first + k;
          long aTable = k == 0 ? leftTable : nodeElementIds.tableIdAt(nodeStart + k - 1);
          long aOffset = k == 0 ? leftOffset : nodeElementIds.offsetAt(nodeStart + k - 1);
          long bTable = k == hops - 1 ? rightTable : nodeElementIds.tableIdAt(nodeStart + k);
          long bOffset = k == hops - 1 ? rightOffset : nodeElementIds.offsetAt(nodeStart + k);
          if (oriented) {
            boolean fromA = sources.tableIdAt(e) == aTable && sources.offsetAt(e) == aOffset;
            dstOut.setId(e, fromA ? bTable : aTable, fromA ? bOffset : aOffset);
          } else if (forwardRel) {
            srcOut.setId(e, aTable, aOffset);
            dstOut.setId(e, bTable, bOffset);
          } else {
            srcOut.setId(e, bTable, bOffset);
            dstOut.setId(e, aTable, aOffset);
          }
          idOut.setId(e, ids.tableIdAt(start + k), ids.offsetAt(start + k));
        }
      }
      elements.child(0).setBaseAndCount(0, count);
      elements.child(1).setBaseAndCount(0, count);
      elements.child(rels.idField()).setBaseAndCount(0, count);
      writeLabels(elements.child(rels.labelField()), ids, first, count, rels);
      gatherProperties(
          elements, ids, first, count, relTable, rels, relForms, relCopies, "rel", !oriented);
    }

    /**
     * {@code _LABEL}: the label of each element's table ID, written through one UTF-8 reservation
     * from the constant label segments. Writing per element through {@link NestedKernels#label}
     * would commit one UTF-8 row at a time; a table ID without a label fails as that definition
     * does ({@link NestedKernels#labelFailure}).
     */
    private void writeLabels(
        ValueVector out, VectorView ids, int first, int count, ElementSpec spec) {
      MemorySegment[] labels = spec == nodes ? nodeLabels : relLabels;
      out.resetForReuse();
      out.setBaseAndCount(0, count);
      long total = 0;
      for (int e = 0; e < count; e++) {
        total += labels[labelIndex(spec, ids.tableIdAt(first + e))].byteSize();
      }
      long cursor = out.reserveUtf8(0, total);
      VectorView view = out.openWriteView(0, count);
      MemorySegment data = view.data();
      MemorySegment ends = view.offsets();
      long base = view.base();
      for (int e = 0; e < count; e++) {
        MemorySegment label = labels[labelIndex(spec, ids.tableIdAt(first + e))];
        MemorySegment.copy(label, 0, data, cursor, label.byteSize());
        cursor += label.byteSize();
        ends.set(NativeLayouts.LE_INT, (base + e + 1) << 2, (int) cursor);
      }
      out.commitUtf8(0, count);
    }

    private int labelIndex(ElementSpec spec, long tableId) {
      long[] tables = spec.labelTables();
      for (int t = 0; t < tables.length; t++) {
        if (tables[t] == tableId) {
          return t;
        }
      }
      throw NestedKernels.labelFailure(tableId);
    }

    /** Every property field, gathered from the element rows of {@code table}. */
    private void gatherProperties(
        ValueVector elements,
        VectorView ids,
        int first,
        int count,
        HashTable table,
        ElementSpec spec,
        ValueForm[] forms,
        NestedValues copies,
        String kind,
        boolean resolve) {
      if (table == null) {
        return;
      }
      if (resolve) {
        resolveRows(ids, first, count, table, kind);
      }
      for (int f = 0; f < forms.length; f++) {
        int column = spec.payloadColumns()[f];
        if (column < 0) {
          continue;
        }
        ValueVector field = elements.child(f);
        if (!forms[f].nested()) {
          gatherColumn(field, forms[f], column, table, count);
          continue;
        }
        // A nested field is a struct child of the element domain: copied row by row as a child
        // range, which writes into the element domain's grown capacity.
        field.resetForReuse();
        long copied = 0;
        for (int e = 0; e < count; e++) {
          RowBuffer payloads = table.payloads(refs[e]);
          copied +=
              copies.writeChildRange(
                  0, f, payloads.nestedView(column), (int) table.localRow(refs[e]), 1, field, e);
        }
        field.setBaseAndCount(0, count);
        metrics.recordCopy(
            io.github.semyonsinchenko.ladybug4j.common.memory.CopyReason.RESULT, copied);
      }
    }

    /** One flat payload column of the {@link #refs} rows into elements {@code [0, count)}. */
    private void gatherColumn(
        ValueVector field, ValueForm form, int column, HashTable table, int count) {
      TableColumnGather.write(
          table,
          TableColumnGather.Part.PAYLOAD,
          form,
          column,
          refs,
          positions,
          count,
          field,
          count,
          null,
          metrics);
    }

    /** {@link #refs}: the build row of each element, which must have one. */
    private void resolveRows(VectorView ids, int first, int count, HashTable table, String kind) {
      refs = HeapScratch.ensure(refs, count, count);
      positions = HeapScratch.ensure(positions, count, count);
      for (int e = 0; e < count; e++) {
        long tableId = ids.tableIdAt(first + e);
        long offset = ids.offsetAt(first + e);
        long row = lookup(table, tableId, offset);
        if (row < 0) {
          throw new IllegalStateException(
              "path-property probe "
                  + id
                  + ": no build row for "
                  + kind
                  + " _ID "
                  + tableId
                  + ":"
                  + offset
                  + " of "
                  + relName);
        }
        refs[e] = row;
        positions[e] = e;
      }
    }

    @Override
    public void close() {
      relCopies.close();
      nodeCopies.close();
    }
  }
}
