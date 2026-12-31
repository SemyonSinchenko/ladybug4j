package io.github.semyonsinchenko.ladybug4j.storage;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatException;
import io.github.semyonsinchenko.ladybug4j.common.contract.NativeFormat;
import io.github.semyonsinchenko.ladybug4j.common.support.UnsupportedFeatureException;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.storage.StorageMetadata.NodeGroupMetadata;
import io.github.semyonsinchenko.ladybug4j.storage.model.ScanMetrics;
import java.util.ArrayList;
import java.util.List;

/**
 * A node group: the durable chunking unit of node table column data, holding the checkpointed
 * chunked groups of one {@value NativeFormat#NODE_GROUP_SIZE}-row window and mirroring native
 * {@code NodeGroup::scan}: morsels span at most one vector capacity, never cross a chunked-group
 * boundary, and honor the declared chunked-group row counts. Rows below the first chunked group's
 * start row are deleted offsets that no scan or lookup returns.
 *
 * <p>The enabled semi mask checks twice like native {@code NodeTable::applySemiMaskFilter}: a cheap
 * range pre-check avoids column I/O for morsels without masked offsets, and the final intersection
 * keeps only masked rows.
 *
 * <p>Lifetime: derived metadata of one open table ({@code EXECUTION_GLOBAL}); no buffers or leases
 * are owned.
 */
public final class NodeGroup {

  private final long groupIndex;
  private final List<ChunkedNodeGroup> chunkedGroups;

  private NodeGroup(long groupIndex, List<ChunkedNodeGroup> chunkedGroups) {
    this.groupIndex = groupIndex;
    this.chunkedGroups = chunkedGroups;
  }

  /** The node group's position in its table. */
  long groupIndex() {
    return groupIndex;
  }

  /** The checkpointed chunked groups in row order. */
  List<ChunkedNodeGroup> chunkedGroups() {
    return chunkedGroups;
  }

  /** Whether the node-group-local row is committed-visible. */
  boolean isVisible(long rowInGroup) {
    if (rowInGroup < 0 || rowInGroup >= numRows()) {
      return false;
    }
    // Indexed: an iterator here would allocate on every lookup wherever escape analysis does not
    // remove it, such as before C2 compiles the lookup path.
    for (int i = 0; i < chunkedGroups.size(); i++) {
      ChunkedNodeGroup chunked = chunkedGroups.get(i);
      long end = chunked.startRowIdx() + chunked.numRows();
      if (rowInGroup >= chunked.startRowIdx() && rowInGroup < end) {
        return chunked.isVisible(rowInGroup - chunked.startRowIdx());
      }
    }
    return false;
  }

  /** The declared row count: the last chunked group's end. */
  long numRows() {
    return chunkedGroups.isEmpty()
        ? 0
        : chunkedGroups.get(chunkedGroups.size() - 1).startRowIdx()
            + chunkedGroups.get(chunkedGroups.size() - 1).numRows();
  }

  /**
   * Validates and builds one node group from decoded metadata. CSR-format groups belong to the
   * relationship path ({@link CsrGroup}) and fail deterministically here before any page read.
   */
  static NodeGroup open(
      String tableName, NodeGroupMetadata metadata, int columnCount, long filePageCount) {
    if (metadata.isCsr()) {
      throw new UnsupportedFeatureException(
          StorageContracts.CSR_GROUP,
          tableName
              + " node group "
              + metadata.groupIndex()
              + ": CSR relationship groups read through storage.CsrGroup, not the node-table path");
    }
    if (metadata.checkpointed() == null) {
      throw new FormatException(
          tableName + " node group " + metadata.groupIndex() + " carries no checkpointed data");
    }
    List<ChunkedNodeGroup> chunkedGroups = new ArrayList<>();
    // A checkpointed REGULAR node group serializes exactly one chunked-group body in v0.22.1. Its
    // first chunked group may start past row 0: a checkpoint of a group whose rows were all deleted
    // flushes an empty chunked group starting at the old row count (NodeGroup::checkpoint,
    // ChunkedNodeGroup::flushEmpty), and later inserts append to it. Rows below the start are
    // deleted offsets; native NodeGroup::scanInternal skips them.
    List<StorageMetadata.ChunkedGroupBody> bodies = List.of(metadata.checkpointed().body());
    ChunkedNodeGroup previous = null;
    for (int i = 0; i < bodies.size(); i++) {
      ChunkedNodeGroup chunked =
          ChunkedNodeGroup.open(
              tableName, bodies.get(i), columnCount, filePageCount, metadata.groupIndex());
      if (previous != null) {
        long expectedStart = previous.startRowIdx() + previous.numRows();
        if (chunked.startRowIdx() != expectedStart) {
          throw new FormatException(
              tableName
                  + " node group "
                  + metadata.groupIndex()
                  + ": chunked group "
                  + i
                  + " starts at row "
                  + chunked.startRowIdx()
                  + " but the previous group ends at "
                  + expectedStart);
        }
      }
      chunkedGroups.add(chunked);
      previous = chunked;
    }
    return new NodeGroup(metadata.groupIndex(), chunkedGroups);
  }

  /**
   * Moves the row cursor past the window it holds, which has no masked offset, to the next masked
   * offset of the chunked group ending at row {@code chunkEnd}, or to the group's end: a sparse
   * mask's empty windows cost one word scan instead of one metadata pass each. The skipped windows
   * count their projected pages, one batch at a time, as if each had been checked.
   *
   * @param groupBase the absolute node offset of this node group's row 0
   */
  private static void skipToNextMasked(
      NodeGroupScanState state, SemiMask mask, long groupBase, long chunkEnd) {
    long end = Math.min(chunkEnd, state.scanEndRow);
    long next = mask.nextMasked(groupBase + state.nextRowToScan, groupBase + end);
    long target = next < 0 ? end : next - groupBase;
    long batches = (target - state.nextRowToScan + state.batchCapacity - 1) / state.batchCapacity;
    state.metrics.recordPagesSkipped(
        ScanMetrics.SkipReason.SEMI_MASK_EMPTY, batches * state.projectedPageCount());
    state.nextRowToScan = target;
  }

  /**
   * Scans the next morsel of at most {@code state.batchCapacity} rows, native {@code
   * DEFAULT_VECTOR_CAPACITY}, into {@code output} as one dense batch and returns its row count, or
   * {@code -1} when the node group is exhausted. Advances the state's chunked-group and row
   * cursors.
   */
  int scan(NodeGroupScanState state, DataChunk output) {
    if (state.chunkedGroupIdx < 0) {
      state.chunkedGroupIdx = 0;
    }
    while (state.chunkedGroupIdx < chunkedGroups.size()) {
      ChunkedNodeGroup chunked = chunkedGroups.get(state.chunkedGroupIdx);
      long chunkEnd = chunked.startRowIdx() + chunked.numRows();
      if (state.nextRowToScan >= chunkEnd) {
        state.chunkedGroupIdx++;
        continue;
      }
      if (state.nextRowToScan < chunked.startRowIdx()) {
        // Rows below the first chunked group's start are deleted offsets (see open).
        state.nextRowToScan = chunked.startRowIdx();
      }
      if (state.nextRowToScan >= state.scanEndRow) {
        return -1;
      }
      int rowIdxInChunk = (int) (state.nextRowToScan - chunked.startRowIdx());
      int numRowsToScan =
          (int)
              Math.min(
                  Math.min(chunked.numRows() - rowIdxInChunk, state.batchCapacity),
                  state.scanEndRow - state.nextRowToScan);
      long startNodeOffset =
          groupIndex * (long) NativeFormat.NODE_GROUP_SIZE + chunked.startRowIdx();
      // Opening resolves metadata and codecs only; no page is read.
      state.openColumnsFor(chunked, state.chunkedGroupIdx, chunked.chunks());
      // Cheap semi-mask range pre-check: skip column I/O when the morsel holds no masked offset.
      SemiMask mask = state.semiMask != null && state.semiMask.isEnabled() ? state.semiMask : null;
      if (mask != null) {
        long morselStart = startNodeOffset + rowIdxInChunk;
        if (!mask.anyMasked(morselStart, morselStart + numRowsToScan)) {
          skipToNextMasked(state, mask, morselStart - state.nextRowToScan, chunkEnd);
          continue;
        }
      }
      int emitted =
          chunked.scan(state, rowIdxInChunk, numRowsToScan, startNodeOffset, mask, output);
      state.nextRowToScan += numRowsToScan;
      if (emitted > 0) {
        return emitted;
      }
      // The morsel was fully dropped (zone map, visibility, or mask); the loop slides the window
      // to the next morsel of the same chunked group until the group is exhausted.
    }
    return -1;
  }

  /**
   * Decodes the group-local row {@code rowInGroup} into row 0 of {@code output} through the chunked
   * group holding it. Returns 1, or 0 when the row is past the group's rows or not visible.
   */
  int lookup(NodeGroupScanState state, long rowInGroup, DataChunk output) {
    for (int c = 0; c < chunkedGroups.size(); c++) {
      ChunkedNodeGroup chunked = chunkedGroups.get(c);
      if (rowInGroup < chunked.startRowIdx() + chunked.numRows()) {
        if (rowInGroup < chunked.startRowIdx()) {
          return 0;
        }
        // Opening resolves metadata and codecs only; no page is read.
        state.openColumnsFor(chunked, c, chunked.chunks());
        long startNodeOffset =
            groupIndex * (long) NativeFormat.NODE_GROUP_SIZE + chunked.startRowIdx();
        return chunked.lookup(
            state, (int) (rowInGroup - chunked.startRowIdx()), startNodeOffset, output);
      }
    }
    return 0;
  }
}
