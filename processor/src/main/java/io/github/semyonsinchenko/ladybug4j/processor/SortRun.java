package io.github.semyonsinchenko.ladybug4j.processor;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.NativeLayouts;
import io.github.semyonsinchenko.ladybug4j.common.memory.BufferLease;
import io.github.semyonsinchenko.ladybug4j.common.memory.CopyReason;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryOwner;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemorySizes;
import io.github.semyonsinchenko.ladybug4j.common.memory.PublicationRetain;
import io.github.semyonsinchenko.ladybug4j.common.vector.ScratchBuffers;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import java.lang.foreign.MemorySegment;
import java.util.List;

/**
 * One worker's sorted run of an order-by (change 45 design D2): the rows the sink appended, and,
 * once {@link #sort sorted}, their order.
 *
 * <ul>
 *   <li>{@link #payloads}: one row per stored row, the payload columns of the flat part in the
 *       {@link RowBuffer#forHashTable} layout;
 *   <li>{@link #lists}: per unflat payload group, its columns for every row's selected tuples, with
 *       an int64 offsets column of {@code rows + 1} entries, the Arrow {@code large_list} offsets;
 *   <li>the int64 weight column: the multiplicity of the row's input batch;
 *   <li>the key-record column: one {@link OrderKeys} record per row, whose suffix is the row number
 *       in the other columns.
 * </ul>
 *
 * Sorting moves records only; every other column stays in append order. Every buffer is leased
 * through {@link ScratchBuffers} from the query governor in {@code scope}; the record, weight, and
 * offsets columns double, and the row buffers grow geometrically. A sorted run is not appended to
 * again except after a top-k {@link #compact}, which builds a fresh run.
 *
 * <p>Lifetime: written by one worker, published at its sink's combine, then read by the result
 * scan, which closes it when its rows are merged ({@code EXECUTION_GLOBAL}); its scope closes with
 * it.
 */
final class SortRun implements AutoCloseable {

  /** One growable governed buffer and its lease. */
  private static final class Column {
    MemoryOwner owner;
    BufferLease lease;
    MemorySegment segment;

    long size() {
      return segment == null ? 0 : segment.byteSize();
    }
  }

  private final OrderKeys keys;
  private final MemoryGovernor governor;
  private final MemoryScope scope;
  // The rows of the first allocation of every column: the execution's vector capacity.
  private final int initialRows;
  final RowBuffer payloads;
  final RowBuffer[] lists;
  private final List<VectorLayout> payloadLayouts;
  private final List<List<VectorLayout>> listLayouts;
  private final Column records = new Column();
  private final Column weights = new Column();
  private final Column[] listOffsets;
  private final Column scratch = new Column();
  private long[] listIndexScratch = new long[0];
  private long rows;
  private long capacity;
  private boolean sorted;
  private boolean closed;

  /**
   * @param scope the run's own scope, closed with it
   * @param initialRows the rows of the first allocation of every column, the vector capacity
   */
  SortRun(
      OrderKeys keys,
      List<VectorLayout> payloadLayouts,
      List<List<VectorLayout>> listLayouts,
      MemoryGovernor governor,
      MemoryScope scope,
      int initialRows) {
    this.keys = keys;
    this.governor = governor;
    this.scope = scope;
    this.initialRows = initialRows;
    this.payloadLayouts = List.copyOf(payloadLayouts);
    this.listLayouts = List.copyOf(listLayouts);
    this.lists = new RowBuffer[listLayouts.size()];
    this.listOffsets = new Column[listLayouts.size()];
    RowBuffer created = null;
    try {
      created = RowBuffer.forHashTable(payloadLayouts, governor, scope, initialRows);
      for (int g = 0; g < lists.length; g++) {
        lists[g] = RowBuffer.forHashTable(listLayouts.get(g), governor, scope, initialRows);
        listOffsets[g] = new Column();
      }
    } catch (RuntimeException | Error failure) {
      RuntimeException cleanup = Cleanup.close(created, null);
      for (RowBuffer list : lists) {
        cleanup = Cleanup.close(list, cleanup);
      }
      cleanup = Cleanup.close(scope, cleanup);
      if (cleanup != null) {
        failure.addSuppressed(cleanup);
      }
      throw failure;
    }
    this.payloads = created;
  }

  OrderKeys keys() {
    return keys;
  }

  long rows() {
    return rows;
  }

  /** The record column; valid until the next {@link #reserve}. */
  MemorySegment records() {
    return records.segment == null ? MemorySegment.NULL : records.segment;
  }

  /**
   * Makes room for {@code count} more rows in the record, weight, and offsets columns and returns
   * the record column, whose records {@code [rows(), rows() + count)} the caller then encodes.
   */
  MemorySegment reserve(int count) {
    requireOpen();
    long needed = MemorySizes.checkedAdd(rows, count);
    if (needed > capacity) {
      long next = Math.max(initialRows, capacity);
      while (next < needed) {
        next = MemorySizes.checkedMultiply(next, 2);
      }
      grow(
          records,
          MemorySizes.checkedMultiply(next, keys.recordBytes()),
          rows * keys.recordBytes());
      grow(weights, MemorySizes.checkedMultiply(next, Long.BYTES), rows * Long.BYTES);
      long offsetBytes = MemorySizes.checkedMultiply(MemorySizes.checkedAdd(next, 1), Long.BYTES);
      for (Column offsets : listOffsets) {
        grow(offsets, offsetBytes, (rows + 1) * Long.BYTES);
      }
      capacity = next;
    }
    sorted = false;
    return records.segment;
  }

  /**
   * Publishes the {@code count} rows whose records, payloads, and list tuples were written: sets
   * their row numbers and weights and, for a run with lists, which takes one row per batch, the
   * lists' end offsets.
   */
  void commit(int count, long weight) {
    if (lists.length > 0 && count > 1) {
      throw new IllegalStateException("a run with unflat payload groups appends one row a batch");
    }
    MemorySegment recordColumn = records.segment;
    MemorySegment weightColumn = weights.segment;
    for (int i = 0; i < count; i++) {
      long row = rows + i;
      keys.setRowNumber(recordColumn, row, row);
      weightColumn.set(NativeLayouts.LE_LONG, row << 3, weight);
    }
    for (int g = 0; g < lists.length && count == 1; g++) {
      listOffsets[g].segment.set(NativeLayouts.LE_LONG, (rows + 1) << 3, lists[g].rows());
    }
    rows += count;
    if (payloads.rows() != rows) {
      throw new IllegalStateException(
          "payload rows " + payloads.rows() + " differ from records " + rows);
    }
  }

  /** The weight of the row with row number {@code row}. */
  long weight(long row) {
    return weights.segment.get(NativeLayouts.LE_LONG, row << 3);
  }

  /** The first tuple of list group {@code group} of the row with row number {@code row}. */
  long listStart(int group, long row) {
    return listOffsets[group].segment.get(NativeLayouts.LE_LONG, row << 3);
  }

  /** The tuple count of list group {@code group} of the row with row number {@code row}. */
  int listCount(int group, long row) {
    MemorySegment offsets = listOffsets[group].segment;
    return (int)
        (offsets.get(NativeLayouts.LE_LONG, (row + 1) << 3)
            - offsets.get(NativeLayouts.LE_LONG, row << 3));
  }

  /**
   * One publication retain of the weight column, taken from its lease, for writing it as an Arrow
   * buffer; {@code null} before the first row.
   */
  PublicationRetain retainWeights() {
    return weights.lease == null ? null : weights.lease.retainForPublication();
  }

  /**
   * Sorts the records (design D4), checking {@code cancellation} once per radix pass and per tie
   * range work unit.
   */
  void sort(Runnable cancellation) {
    requireOpen();
    if (!sorted && rows > 1) {
      if (rows > RunSort.INSERTION_ROWS) {
        grow(scratch, Math.max(scratch.size(), rows * keys.recordBytes()), 0);
      } else if (scratch.segment == null) {
        grow(scratch, keys.recordBytes(), 0);
      }
      RunSort.sort(this, records.segment, scratch.segment, cancellation);
    }
    sorted = true;
  }

  /**
   * A fresh run holding this sorted run's first {@code k} rows in sorted order, numbered {@code 0}
   * to {@code k - 1}, in {@code target}; this run is left unchanged for its caller to close.
   */
  SortRun compact(long k, MemoryScope target, long[] rowScratch) {
    if (!sorted) {
      throw new IllegalStateException("compacting an unsorted run");
    }
    long kept = Math.min(k, rows);
    SortRun fresh = new SortRun(keys, payloadLayouts, listLayouts, governor, target, initialRows);
    try {
      int batch = rowScratch.length;
      for (long first = 0; first < kept; first += batch) {
        int count = (int) Math.min(batch, kept - first);
        MemorySegment out = fresh.reserve(count);
        long base = fresh.rows;
        for (int i = 0; i < count; i++) {
          rowScratch[i] = keys.rowNumber(records.segment, first + i);
        }
        MemorySegment.copy(
            records.segment,
            first * keys.recordBytes(),
            out,
            base * keys.recordBytes(),
            (long) count * keys.recordBytes());
        governor.metrics().recordCompaction(0, (long) count * keys.recordBytes());
        fresh.payloads.appendRows(payloads, rowScratch, count);
        if (lists.length == 0) {
          for (int i = 0; i < count; i++) {
            fresh.weights.segment.set(
                NativeLayouts.LE_LONG, (base + i) << 3, weight(rowScratch[i]));
          }
          for (int i = 0; i < count; i++) {
            keys.setRowNumber(out, base + i, base + i);
          }
          fresh.rows += count;
          continue;
        }
        for (int i = 0; i < count; i++) {
          long row = rowScratch[i];
          long newRow = fresh.rows;
          for (int g = 0; g < lists.length; g++) {
            fresh.appendListRange(g, lists[g], listStart(g, row), listCount(g, row));
          }
          keys.setRowNumber(out, newRow, newRow);
          fresh.weights.segment.set(NativeLayouts.LE_LONG, newRow << 3, weight(row));
          for (int g = 0; g < lists.length; g++) {
            fresh.listOffsets[g].segment.set(
                NativeLayouts.LE_LONG, (newRow + 1) << 3, fresh.lists[g].rows());
          }
          fresh.rows++;
        }
      }
      fresh.sorted = true;
      return fresh;
    } catch (RuntimeException | Error failure) {
      RuntimeException cleanup = Cleanup.close(fresh, null);
      if (cleanup != null) {
        failure.addSuppressed(cleanup);
      }
      throw failure;
    }
  }

  private void appendListRange(int group, RowBuffer source, long start, int count) {
    if (count == 0) {
      return;
    }
    long[] indexes = listIndexes(count);
    for (int i = 0; i < count; i++) {
      indexes[i] = start + i;
    }
    lists[group].appendRows(source, indexes, count);
  }

  private long[] listIndexes(int count) {
    if (listIndexScratch.length < count) {
      listIndexScratch = new long[Math.max(count, initialRows)];
    }
    return listIndexScratch;
  }

  /** The native bytes of every column, scratch included. */
  long allocatedBytes() {
    long total = records.size() + weights.size() + scratch.size() + payloads.allocatedBytes();
    for (int g = 0; g < lists.length; g++) {
      total += listOffsets[g].size() + lists[g].allocatedBytes();
    }
    return total;
  }

  /** Releases the sort scratch, which a sealed run no longer needs. */
  void releaseScratch() {
    release(scratch);
  }

  /**
   * Replaces {@code column} with a zeroed buffer of at least {@code bytes}, carrying {@code used}
   * bytes over, unless it is large enough. The request is rounded to the capacity the allocator
   * hands out, which the governor reserves anyway; record widths are not powers of two.
   */
  private void grow(Column column, long bytes, long used) {
    if (column.segment != null && bytes <= column.segment.byteSize()) {
      return;
    }
    long rounded = MemorySizes.roundedAllocationBytes(bytes);
    ScratchBuffers.Allocation allocation =
        column.segment == null
            ? ScratchBuffers.allocate(rounded, governor, scope)
            : ScratchBuffers.allocateGrown(rounded, governor, scope);
    MemoryOwner owner = allocation.owner();
    BufferLease lease = allocation.lease();
    MemorySegment segment = lease.segment();
    if (column.segment != null && used > 0) {
      MemorySegment.copy(column.segment, 0, segment, 0, used);
      governor.metrics().recordCopy(CopyReason.GROW, used);
    }
    release(column);
    column.owner = owner;
    column.lease = lease;
    column.segment = segment;
  }

  private static void release(Column column) {
    if (column.lease != null) {
      column.lease.close();
    }
    if (column.owner != null) {
      column.owner.close();
    }
    column.lease = null;
    column.owner = null;
    column.segment = null;
  }

  private void requireOpen() {
    if (closed) {
      throw new IllegalStateException("sort run is closed");
    }
  }

  @Override
  public void close() {
    if (closed) {
      return;
    }
    closed = true;
    release(records);
    release(weights);
    release(scratch);
    for (Column offsets : listOffsets) {
      if (offsets != null) {
        release(offsets);
      }
    }
    RuntimeException failure = Cleanup.close(payloads, null);
    for (RowBuffer list : lists) {
      failure = Cleanup.close(list, failure);
    }
    failure = Cleanup.close(scope, failure);
    if (failure != null) {
      throw failure;
    }
  }
}
