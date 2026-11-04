package io.github.semyonsinchenko.ladybug4j.processor;

import io.github.semyonsinchenko.ladybug4j.common.contract.Limits;
import io.github.semyonsinchenko.ladybug4j.common.contract.NativeFormat;
import io.github.semyonsinchenko.ladybug4j.common.memory.CopyReason;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorView;
import io.github.semyonsinchenko.ladybug4j.expression.DataPos;
import io.github.semyonsinchenko.ladybug4j.function.row.BooleanValues;
import io.github.semyonsinchenko.ladybug4j.function.row.FixedWidthValues;
import io.github.semyonsinchenko.ladybug4j.function.row.InternalIdValues;
import io.github.semyonsinchenko.ladybug4j.function.row.Utf8Values;
import io.github.semyonsinchenko.ladybug4j.function.row.ValueForm;
import io.github.semyonsinchenko.ladybug4j.storage.NodeTableScan;
import io.github.semyonsinchenko.ladybug4j.storage.NodeTableSource;
import java.util.List;
import java.util.Map;

/**
 * The primary-key lookup join: native {@code QueryPrimaryKeyLookup} ({@code
 * src/processor/operator/query_primary_key_lookup.cpp}) for the internal-ID key the {@code v0.22.1}
 * join-order planner gives it. Each batch of its input exposes one flat outer row; the row's node
 * internal ID resolves directly to its offset, as native {@code NodeTable::lookupPK} does for an
 * {@code INTERNAL_ID} key, so no primary-key index is ever probed and every index mode behaves the
 * same. A null key, a key of another table, an offset at or past the committed row count, and a
 * deleted row produce no output, and the operator pulls the next outer row. A resolved row's
 * properties are written at the outer row's position into vectors this operator owns in the key's
 * chunk.
 *
 * <p>Properties are read through a worker-local node scan of the aligned vector-capacity window
 * holding the offset, as {@link PrimaryKeyScanNodeTable} reads one row; the decoded window is kept
 * until a later key leaves it, so keys clustered in one window decode it once. Every outer row
 * counts one {@link QueryProfile.Metric#LOOKUPS lookup}.
 *
 * <p>Lifetime: immutable prototype ({@code IMMUTABLE_PLAN}); the scan state, the window chunk, and
 * the output vectors are worker-local, allocated once in the worker scope, and reused for every
 * outer row.
 */
public final class QueryPrimaryKeyLookup implements PhysicalOperator {

  private final int id;
  private final PhysicalOperator child;
  private final String alias;
  private final NodeTableSource table;
  private final DataPos key;
  private final List<Integer> columnIds;
  private final List<DataPos> outputs;
  private final int[] outputScope;
  private final int hash;

  /**
   * @param key the outer row's node internal ID, in a flat group
   * @param columnIds the internal-ID column followed by one stored column per fetched property
   * @param outputs the output position of each fetched property, in the key's chunk
   */
  QueryPrimaryKeyLookup(
      int id,
      PhysicalOperator child,
      String alias,
      NodeTableSource table,
      DataPos key,
      List<Integer> columnIds,
      List<DataPos> outputs,
      int[] outputScope) {
    if (columnIds.size() != outputs.size() + 1
        || columnIds.getFirst() != NodeTableSource.INTERNAL_ID_COLUMN_ID) {
      throw new IllegalArgumentException("the internal-ID column, then one column per output");
    }
    for (DataPos output : outputs) {
      if (output.chunkPosition() != key.chunkPosition()) {
        throw new IllegalArgumentException("lookup outputs live in the key's chunk");
      }
    }
    this.id = id;
    this.child = child;
    this.alias = alias;
    this.table = table;
    this.key = key;
    this.columnIds = List.copyOf(columnIds);
    this.outputs = List.copyOf(outputs);
    this.outputScope = outputScope.clone();
    this.hash = 31 * id + PhysicalOperatorType.QUERY_PRIMARY_KEY_LOOKUP.stableCode();
  }

  @Override
  public int id() {
    return id;
  }

  @Override
  public PhysicalOperatorType type() {
    return PhysicalOperatorType.QUERY_PRIMARY_KEY_LOOKUP;
  }

  @Override
  public List<PhysicalOperator> children() {
    return List.of(child);
  }

  @Override
  public OperatorLocalState createLocalState(WorkerContext worker, OperatorLocalState input) {
    return new LocalState(worker, input);
  }

  @Override
  public String describe() {
    return "table="
        + table.tableName()
        + " alias="
        + alias
        + " key="
        + key.chunkPosition()
        + ":"
        + key.vectorPosition()
        + " columns="
        + columnIds.subList(1, columnIds.size())
        + " out->"
        + PhysicalPlan.positions(outputs);
  }

  @Override
  public int hashCode() {
    return hash;
  }

  @Override
  public boolean equals(Object other) {
    return this == other;
  }

  private final class LocalState extends StreamingState {

    private final OperatorLocalState input;
    private final DataChunk[] chunks;
    private final DataChunk keyChunk;
    private final ValueVector keyVector;
    private final MemoryMetrics metrics;
    private final long tableId;
    private final long committedRows;
    private NodeTableScan rows;
    private DataChunk window;
    private ValueVector[] windowVectors;
    private ValueVector[] outputVectors;
    private final VectorView[] windowViews;
    private long windowStart = -1;
    private int windowCount;

    LocalState(WorkerContext worker, OperatorLocalState input) {
      super(id, worker);
      this.input = input;
      this.chunks = worker.chunks().toArray(DataChunk[]::new);
      this.keyChunk = worker.chunk(key.chunkPosition());
      this.keyVector = keyChunk.vector(key.vectorPosition());
      this.metrics = worker.governor().metrics();
      this.tableId = table.tableId();
      this.committedRows = table.cardinality();
      this.windowViews = new VectorView[columnIds.size()];
      try {
        rows =
            table.scan(
                worker.snapshot(), columnIds, Map.of(), null, worker.governor(), worker.scope());
        List<VectorLayout> layouts = rows.vectorLayouts();
        window =
            DataChunk.create(Limits.DEFAULT_VECTOR_CAPACITY, worker.governor(), worker.scope());
        windowVectors = VectorLayouts.install(window, layouts, worker.governor(), worker.scope());
        // One allocation call, so the output vectors' validity bitmaps can share one owner.
        ValueVector[] allocated =
            ValueVector.allocateAll(
                layouts.subList(1, 1 + outputs.size()),
                keyChunk.capacity(),
                keyChunk.state(),
                worker.governor(),
                worker.scope());
        outputVectors = new ValueVector[outputs.size()];
        for (int c = 0; c < outputVectors.length; c++) {
          try {
            keyChunk.setVector(outputs.get(c).vectorPosition(), allocated[c]);
          } catch (RuntimeException | Error failure) {
            for (int rest = c; rest < allocated.length; rest++) {
              allocated[rest].close();
            }
            throw failure;
          }
          // The key chunk, and so the worker's result set, closes the accepted vector.
          outputVectors[c] = allocated[c];
        }
      } catch (RuntimeException | Error failure) {
        close();
        throw failure;
      }
    }

    /** Native {@code getNextTuplesInternal}: pulls outer rows until one resolves. */
    @Override
    boolean next() {
      while (true) {
        if (!input.getNextTuple()) {
          return false;
        }
        profile.add(QueryProfile.Metric.LOOKUPS, operatorId, 1);
        SelectionVector selection = keyChunk.state().selection();
        int position = selection.lastPosition();
        int row = resolve(keyVector.view(), position);
        if (row < 0) {
          continue;
        }
        long copied = 0;
        int domain = selection.domainCount();
        for (int c = 0; c < outputVectors.length; c++) {
          copied += copy(windowViews[c + 1], row, outputVectors[c], position, domain);
        }
        metrics.recordCopy(CopyReason.RESULT, copied);
        profile.add(QueryProfile.Metric.MATCHES, operatorId, 1);
        profile.add(QueryProfile.Metric.BYTES_COPIED, operatorId, copied);
        profile.add(QueryProfile.Metric.SELECTED_ROWS, operatorId, 1);
        profile.add(
            QueryProfile.Metric.OUTPUT_ROWS,
            operatorId,
            SelectionEdits.tupleCount(chunks, outputScope, worker.resultSet().multiplicity()));
        return true;
      }
    }

    /**
     * Native {@code NodeTable::lookupPK} on an internal-ID key: the window row of the key's offset,
     * or -1 for a null key, another table's key, an offset outside the committed rows, or a row
     * that is not visible.
     */
    private int resolve(VectorView keys, int position) {
      if (keys.mayHaveNulls() && !keys.isValid(position)) {
        return -1;
      }
      if (keys.tableIdAt(position) != tableId) {
        return -1;
      }
      long offset = keys.offsetAt(position);
      if (offset < 0 || offset >= committedRows || !table.isVisible(offset)) {
        return -1;
      }
      long start = offset - offset % NativeFormat.CHUNKED_NODE_GROUP_CAPACITY;
      if (start != windowStart) {
        decodeWindow(offset, start);
      }
      // The scan emits the window's visible rows densely in ascending offset order.
      VectorView ids = windowViews[0];
      int low = 0;
      int high = windowCount - 1;
      while (low <= high) {
        int middle = (low + high) >>> 1;
        long found = ids.offsetAt(middle);
        if (found < offset) {
          low = middle + 1;
        } else if (found > offset) {
          high = middle - 1;
        } else {
          return middle;
        }
      }
      return -1;
    }

    /** Scans the aligned window starting at {@code start}, which holds {@code offset}. */
    private void decodeWindow(long offset, long start) {
      int group = (int) (offset / NativeFormat.NODE_GROUP_SIZE);
      long groupEnd = (long) group * NativeFormat.NODE_GROUP_SIZE + table.numRowsInNodeGroup(group);
      windowStart = -1;
      windowCount = 0;
      rows.openRange(start, Math.min(groupEnd, start + NativeFormat.CHUNKED_NODE_GROUP_CAPACITY));
      // A window of at most one vector capacity is one morsel.
      if (rows.next(window)) {
        windowCount = window.rowCount();
      }
      for (int slot = 0; slot < windowVectors.length; slot++) {
        windowViews[slot] = windowVectors[slot].view();
      }
      windowStart = start;
    }

    @Override
    public void close() {
      RuntimeException failure = null;
      if (rows != null) {
        ScanNodeTable.recordStorage(profile, operatorId, rows.metrics());
        failure = Cleanup.close(rows, failure);
        rows = null;
      }
      failure = Cleanup.close(window, failure);
      window = null;
      if (failure != null) {
        throw failure;
      }
    }
  }

  /**
   * Copies the value of window row {@code row} to output row {@code position} of a flat group whose
   * row domain is {@code domain}, and returns the bytes copied. Only the exposed position is
   * written; a string vector is reset first, because the UTF-8 append protocol keeps every offset
   * of the domain monotonic.
   */
  private static long copy(VectorView source, int row, ValueVector out, int position, int domain) {
    ValueForm form = ValueForm.of(out.layout());
    if (form.nested()) {
      throw new IllegalStateException("primary-key lookup copies no nested value: " + out.layout());
    }
    boolean isNull = source.mayHaveNulls() && !source.isValid(row);
    if (form == ValueForm.UTF8) {
      out.resetForReuse();
      out.setBaseAndCount(0, domain);
      long start = source.utf8Start(row);
      long length = source.utf8End(row) - start;
      Utf8Values.copyOne(out, position, source.data(), start, length);
      if (isNull) {
        out.setNull(position);
      }
      return length + Integer.BYTES;
    }
    out.setBaseAndCount(0, domain);
    VectorView view = out.openWriteView(position, position + 1);
    if (isNull) {
      view.setNull(0);
    } else {
      if (out.layout().nullable()) {
        view.setValid(0);
      }
      switch (form) {
        case FIXED_1 -> FixedWidthValues.copyVectorByte(source, row, view, 0);
        case FIXED_2 -> FixedWidthValues.copyVectorShort(source, row, view, 0);
        case FIXED_4 -> FixedWidthValues.copyVectorInt(source, row, view, 0);
        case FIXED_8 -> FixedWidthValues.copyVectorLong(source, row, view, 0);
        case FIXED_16 -> FixedWidthValues.copyVectorInt128(source, row, view, 0);
        case BOOLEAN -> BooleanValues.copyVectorValue(source, row, view, 0);
        case INTERNAL_ID -> InternalIdValues.copyVectorValue(source, row, view, 0);
        case UTF8 -> throw new IllegalStateException("a string value is not fixed-width");
        // Node-table scans produce no nested property vectors; the guard above rejects them.
        case LIST, FIXED_LIST, STRUCT, DENSE_UNION -> throw new AssertionError(form);
      }
    }
    return form == ValueForm.INTERNAL_ID ? 16 : Math.max(1, form.byteWidth());
  }
}
