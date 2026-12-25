package io.github.semyonsinchenko.ladybug4j.storage.spi;

import io.github.semyonsinchenko.ladybug4j.catalog.LogicalTypeFrame;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.storage.ColumnPredicateSet;
import io.github.semyonsinchenko.ladybug4j.storage.IndexDescriptor;
import io.github.semyonsinchenko.ladybug4j.storage.IndexReadContext;
import io.github.semyonsinchenko.ladybug4j.storage.ScanRowFilter;
import io.github.semyonsinchenko.ladybug4j.storage.SemiMask;
import java.util.List;
import java.util.Map;

/**
 * The read contract of one node table as the scan and primary-key lookup operators see it: native
 * {@code NodeTable} ({@code src/include/storage/table/node_table.h}) minus everything only storage
 * itself needs. {@link NodeTable} serves it from a native file; test fixtures serve it from memory.
 *
 * <p>Geometry is the native one: node group {@code g} holds offsets {@code [g * NODE_GROUP_SIZE, g
 * * NODE_GROUP_SIZE + numRowsInNodeGroup(g))}, and offsets are dense from zero to {@link
 * #cardinality()}.
 *
 * <p>Lifetime: borrowed from the opened storage ({@code EXECUTION_GLOBAL}); a source owns no
 * buffers or leases that a caller must release. Scans it opens are owned by the caller.
 */
public interface NodeTableSource {

  /**
   * The projection sentinel for the node-internal-ID column, whose values synthesize from the table
   * id and offsets. Distinct from every stored column id.
   */
  int INTERNAL_ID_COLUMN_ID = -1;

  /**
   * The projection sentinel for a property this table does not store, in a scan of several tables
   * that share one output layout (native {@code INVALID_COLUMN_ID}): the scan writes a null row of
   * the caller-installed vector's layout for every emitted row. It may repeat, takes no pushed
   * predicate, and has a {@code null} entry in {@link #scanVectorLayouts}.
   */
  int ABSENT_COLUMN_ID = -2;

  /**
   * The projection sentinel for the node-internal-ID slot of a scan whose IDs no consumer reads,
   * such as the scan under a {@code count(*)}: the slot has the internal-ID layout and the batch's
   * rows, but a source may leave its values unwritten. It takes no pushed predicate and appears at
   * most once, like {@link #INTERNAL_ID_COLUMN_ID}.
   */
  int UNREAD_ID_COLUMN_ID = -3;

  /** The catalog name of the table. */
  String tableName();

  /** The table's catalog identifier. */
  long tableId();

  /** The number of stored property columns (the internal-ID column is not counted). */
  int columnCount();

  /** The catalog name of one stored column. */
  String columnName(int columnId);

  /** The logical type of one stored column. */
  LogicalTypeFrame columnType(int columnId);

  /**
   * The execution vector layout per output slot of a scan projecting {@code columnIds}, without
   * opening a scan; equal to {@link NodeTableScan#vectorLayouts()} of such a scan. An {@link
   * #ABSENT_COLUMN_ID} slot has a {@code null} entry: its layout is the caller's.
   */
  List<VectorLayout> scanVectorLayouts(int[] columnIds);

  /** The committed row count, deleted rows included. */
  long cardinality();

  /** The number of node groups. */
  int numNodeGroups();

  /**
   * The row count of one node group (native {@code getNumTuplesInNodeGroup}).
   *
   * @throws IndexOutOfBoundsException for a group index outside {@code [0, numNodeGroups())}
   */
  long numRowsInNodeGroup(int groupIndex);

  /**
   * Whether a table-local offset is a committed-visible row; offsets outside {@code [0,
   * cardinality())} are not visible.
   */
  boolean isVisible(long offset);

  /** The stored column ID of the table's primary key. */
  int primaryKeyColumnId();

  /**
   * The descriptor of one named index, or {@code null} when the table declares no such index. The
   * primary-key index is named {@code _PK}; its access mode discloses whether lookups use a native
   * index, an index rebuilt in this process, or a scan.
   */
  IndexDescriptor indexDescriptor(String name);

  /**
   * A new worker-local index read context whose scratch {@code governor} admits. The caller owns
   * the context and closes it.
   */
  IndexReadContext newIndexReadContext(MemoryGovernor governor);

  /**
   * Looks up the primary key at {@code keys[position]} and returns its visible row offset, or
   * {@code -1} for a miss or a deleted row. Records the probe in {@code context}'s metrics.
   */
  long lookupPrimaryKey(ValueVector keys, int position, IndexReadContext context);

  /**
   * Looks up every visible row offset of the secondary key at {@code keys[position]} in the index
   * {@code indexName}, in ascending offset order, into {@code out} and returns the filled count, at
   * most {@code maxResults}; {@link IndexReadContext#truncated()} reports a cut-off. A source that
   * declares no secondary index refuses deterministically.
   */
  default int lookupSecondary(
      String indexName,
      ValueVector keys,
      int position,
      long[] out,
      int maxResults,
      IndexReadContext context) {
    throw new UnsupportedOperationException(tableName() + " has no secondary index " + indexName);
  }

  /**
   * Opens a scan over {@code columnIds} in output order inside {@code snapshot}. A column id is
   * either a stored column ({@code 0..columnCount-1}), {@link #INTERNAL_ID_COLUMN_ID}, {@link
   * #UNREAD_ID_COLUMN_ID}, or {@link #ABSENT_COLUMN_ID}; duplicates other than absent slots and
   * unknown ids fail before any read. {@code predicates} attaches an optional {@link
   * ColumnPredicateSet} to an output slot (keyed by slot, not column id) as a pruning hint that a
   * source may ignore: a filter above the scan always re-applies it. {@code semiMask} may be {@code
   * null}. {@code rowFilter} holds scan predicates the source may evaluate before decoding the rest
   * of the projection ({@link ScanRowFilter}); it may be {@code null}. A source that reports {@link
   * #appliesRowFilter} applies an active row filter to every batch, so a scan may own its
   * predicates and no filter above re-applies them; any other source may ignore it. Scratch is
   * allocated through {@code governor} and registered in {@code scope}; the caller closes the
   * returned scan.
   */
  NodeTableScan scan(
      ReadSnapshot snapshot,
      List<Integer> columnIds,
      Map<Integer, ColumnPredicateSet> predicates,
      SemiMask semiMask,
      ScanRowFilter rowFilter,
      MemoryGovernor governor,
      MemoryScope scope);

  /**
   * Whether every scan of this source applies an active {@link ScanRowFilter} before it emits a
   * batch, dropping the rows the filter rejects. Only then may a node scan own its predicates.
   */
  default boolean appliesRowFilter() {
    return false;
  }
}
