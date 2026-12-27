package io.github.semyonsinchenko.ladybug4j.processor.scan;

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
import io.github.semyonsinchenko.ladybug4j.processor.Cleanup;
import io.github.semyonsinchenko.ladybug4j.processor.OperatorLocalState;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalOperator;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalOperatorType;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalPlan;
import io.github.semyonsinchenko.ladybug4j.processor.QueryProfile;
import io.github.semyonsinchenko.ladybug4j.processor.SelectionEdits;
import io.github.semyonsinchenko.ladybug4j.processor.StreamingState;
import io.github.semyonsinchenko.ladybug4j.processor.VectorLayouts;
import io.github.semyonsinchenko.ladybug4j.processor.WorkerContext;
import io.github.semyonsinchenko.ladybug4j.storage.GovernedMemory;
import io.github.semyonsinchenko.ladybug4j.storage.spi.NodeTableScan;
import io.github.semyonsinchenko.ladybug4j.storage.spi.NodeTableSource;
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
 * <p>Properties are read through a worker-local node scan's {@link NodeTableScan#lookup one-row
 * lookup}, as native {@code NodeTable::lookupMultiple} reads each resolved row, so no other row of
 * the offset's window is decoded; a key equal to the previous one reuses the decoded row. Every
 * outer row counts one {@link QueryProfile.Metric#LOOKUPS lookup}.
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
  public QueryPrimaryKeyLookup(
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
    // The offset whose row the window holds, or -1.
    private long decodedOffset = -1;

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
                worker.snapshot(),
                columnIds,
                Map.of(),
                null,
                null,
                new GovernedMemory(worker.governor(), worker.scope()));
        List<VectorLayout> layouts = rows.vectorLayouts();
        window = worker.ownedChunk(id, 0, worker.vectorCapacity());
        windowVectors = VectorLayouts.install(window, layouts, worker);
        // One allocation call, so the output vectors' validity bitmaps can share one owner. The
        // key chunk, and so the worker's result set, closes the accepted vectors.
        int[] slots = new int[outputs.size()];
        for (int c = 0; c < slots.length; c++) {
          slots[c] = outputs.get(c).vectorPosition();
        }
        outputVectors =
            VectorLayouts.installAt(
                keyChunk, slots, layouts.subList(1, 1 + outputs.size()), worker);
      } catch (RuntimeException | Error failure) {
        close();
        throw failure;
      }
    }

    /** Native {@code getNextTuplesInternal}: pulls outer rows until one resolves. */
    @Override
    public boolean next() {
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
      if (offset != decodedOffset) {
        decodedOffset = -1;
        if (!rows.lookup(offset, window)) {
          return -1;
        }
        for (int slot = 0; slot < windowVectors.length; slot++) {
          windowViews[slot] = windowVectors[slot].view();
        }
        decodedOffset = offset;
      }
      return 0;
    }

    @Override
    public void close() {
      RuntimeException failure = null;
      if (rows != null) {
        ScanNodeTable.recordStorage(profile, operatorId, rows.metrics());
        failure = Cleanup.close(rows, failure);
        rows = null;
      }
      try {
        worker.releaseOwnedChunk(window);
      } catch (RuntimeException closeFailure) {
        failure = failure == null ? closeFailure : failure;
      }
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
