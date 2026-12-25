package io.github.semyonsinchenko.ladybug4j.storage.spi;

import io.github.semyonsinchenko.ladybug4j.catalog.LogicalTypeFrame;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.storage.RelDirection;
import io.github.semyonsinchenko.ladybug4j.storage.ScanRowFilter;
import io.github.semyonsinchenko.ladybug4j.storage.SemiMask;
import io.github.semyonsinchenko.ladybug4j.storage.TemporalAdjacencyWindow;
import java.util.List;

/**
 * The read contract of one inner relationship table as the extend operator sees it: native {@code
 * RelTable} ({@code src/include/storage/table/rel_table.h}) minus everything only storage itself
 * needs. {@link RelTable} serves it from a native file; test fixtures serve it from memory.
 *
 * <p>Column 0 is the implicit neighbor internal ID ({@code NBR_ID}), column 1 is the catalog {@code
 * _ID} property, and later columns are catalog relationship properties. A direction the catalog
 * does not store fails every scan, degree, and count call with the stable unsupported-feature
 * diagnostic of {@link StorageContracts#STORAGE_TABLE}.
 *
 * <p>Lifetime: borrowed from the opened storage ({@code EXECUTION_GLOBAL}); a source owns no
 * buffers or leases that a caller must release. Scans it opens are owned by the caller.
 */
public interface RelTableSource {

  /**
   * The projection sentinel for a property this table does not store, in an extend over several
   * relationship tables that share one output layout (native {@code INVALID_COLUMN_ID}): the scan
   * writes a null row of the caller-installed vector's layout for every emitted row, and the slot's
   * entry in {@link RelTableScan#vectorLayouts()} is {@code null}. It may repeat.
   */
  int ABSENT_COLUMN_ID = -1;

  /** The catalog name of the relationship group this table belongs to. */
  String tableName();

  /** The inner relationship table's catalog identifier. */
  long relTableId();

  /** The source node table identifier. */
  long srcTableId();

  /** The destination node table identifier. */
  long dstTableId();

  /** The number of stored columns, including the implicit neighbor-ID column. */
  int columnCount();

  /** The catalog name of one stored column. */
  String columnName(int columnId);

  /** The logical type of one stored column. */
  LogicalTypeFrame columnType(int columnId);

  /** Whether the catalog stores {@code direction}. */
  boolean stores(RelDirection direction);

  /** The stored directions in native order: forward first. */
  List<RelDirection> storedDirections();

  /**
   * The execution vector layout per output slot of a scan projecting {@code columnIds}, without
   * opening it: internal IDs for columns 0 and 1, the stored layout of each property, and a {@code
   * null} entry for an {@link #ABSENT_COLUMN_ID} slot, whose layout is the caller's.
   */
  List<VectorLayout> scanVectorLayouts(int[] columnIds);

  /**
   * Opens a reusable worker-local extend scan over {@code columnIds} (relationship column ids in
   * output order) inside {@code snapshot}. The projection must include the neighbor-ID column 0.
   * {@code mask} filters neighbors and may be {@code null}. {@code rowFilter} holds the extend's
   * predicates over projected properties ({@link ScanRowFilter}); it may be {@code null}, and a
   * source must apply it to every batch it is active for, as the extend owns its predicates and no
   * filter above applies them again. Scratch is allocated through {@code governor} and registered
   * in {@code scope}; the caller closes the returned scan.
   */
  default RelTableScan scan(
      ReadSnapshot snapshot,
      RelDirection direction,
      List<Integer> columnIds,
      SemiMask mask,
      ScanRowFilter rowFilter,
      MemoryGovernor governor,
      MemoryScope scope) {
    return scan(snapshot, direction, columnIds, mask, rowFilter, null, governor, scope);
  }

  /**
   * {@link #scan(ReadSnapshot, RelDirection, List, SemiMask, ScanRowFilter, MemoryGovernor,
   * MemoryScope)} with an optional range argument: while {@code window} has a temporal adjacency
   * attached, each bound node reads only its committed edges inside the window, in ascending native
   * position, and every later step (visibility, mask, neighbor decode, row filter, property decode)
   * runs unchanged on them, so the rows and their order equal the plain extend's with the same
   * owned predicates. The window's owned conjunct must still be part of {@code rowFilter}:
   * narrowing is an optimization, never the predicate's semantics. The scan borrows the window;
   * {@code null} reads every edge.
   */
  RelTableScan scan(
      ReadSnapshot snapshot,
      RelDirection direction,
      List<Integer> columnIds,
      SemiMask mask,
      ScanRowFilter rowFilter,
      TemporalAdjacencyWindow window,
      MemoryGovernor governor,
      MemoryScope scope);

  /** The number of rows of {@code direction}'s bound node table: the nodes a scan may bind. */
  long boundRowCount(RelDirection direction);

  /**
   * The stored list rows of {@code direction}'s bound nodes {@code [start, endExclusive)}, which
   * lie in one node group, from two list offsets without decoding a list: an upper bound on their
   * edges (rows hidden by visibility and the gap rows of a CSR group included), {@code 0} where the
   * group has no lists.
   *
   * @throws IllegalArgumentException if the range is reversed or spans node groups
   */
  long storedListRows(
      ReadSnapshot snapshot,
      MemoryGovernor governor,
      RelDirection direction,
      long start,
      long endExclusive);

  /**
   * The bound nodes of {@code direction} in {@code [start, endExclusive)}, which lie in one node
   * group, whose stored list length exceeds {@code minLength}: {@code (offset, length)} pairs in
   * offset order, the length being the one {@link RelTableScan#sliceLists} cuts.
   *
   * @throws IllegalArgumentException if the range is reversed or spans node groups
   */
  long[] longLists(
      ReadSnapshot snapshot,
      MemoryGovernor governor,
      RelDirection direction,
      long start,
      long endExclusive,
      long minLength);

  /** The exact visible degree of bound node {@code nodeOffset} in {@code direction}. */
  long degree(
      ReadSnapshot snapshot, MemoryGovernor governor, RelDirection direction, long nodeOffset);

  /** The exact visible degree summed over bound nodes {@code [start, endExclusive)}. */
  long count(
      ReadSnapshot snapshot,
      MemoryGovernor governor,
      RelDirection direction,
      long start,
      long endExclusive);
}
