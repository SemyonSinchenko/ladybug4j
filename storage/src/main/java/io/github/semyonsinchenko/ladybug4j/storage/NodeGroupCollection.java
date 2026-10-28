package io.github.semyonsinchenko.ladybug4j.storage;

import io.github.semyonsinchenko.ladybug4j.common.contract.NativeFormat;
import io.github.semyonsinchenko.ladybug4j.storage.StorageMetadata.NodeGroupMetadata;
import io.github.semyonsinchenko.ladybug4j.storage.StorageMetadata.NodeTableStorage;
import java.util.ArrayList;
import java.util.List;

/**
 * The checkpointed node groups of one node table, in native ID order, mirroring the native {@code
 * NodeGroupCollection}: group {@code i} covers rows {@code [i * NODE_GROUP_SIZE, (i+1) *
 * NODE_GROUP_SIZE)}.
 *
 * <p>Lifetime: derived metadata of one open table ({@code EXECUTION_GLOBAL}); no buffers or leases
 * are owned.
 */
public final class NodeGroupCollection {

  private final List<NodeGroup> groups;

  private NodeGroupCollection(List<NodeGroup> groups) {
    this.groups = groups;
  }

  /** The node groups in ID order. */
  public List<NodeGroup> groups() {
    return groups;
  }

  /** The number of checkpointed node groups. */
  public int numGroups() {
    return groups.size();
  }

  /** Whether the table-local node offset is inside a group and committed-visible. */
  boolean isVisible(long offset) {
    if (offset < 0) {
      return false;
    }
    long groupIndex = offset / NativeFormat.NODE_GROUP_SIZE;
    if (groupIndex >= groups.size()) {
      return false;
    }
    NodeGroup group = groups.get((int) groupIndex);
    return group.isVisible(offset % NativeFormat.NODE_GROUP_SIZE);
  }

  /** The declared row count across all groups. */
  public long numRows() {
    long rows = 0;
    for (NodeGroup group : groups) {
      rows += group.numRows();
    }
    return rows;
  }

  /**
   * Validates and builds the collection: the ID-sorted node-group section must be contiguous and
   * match the declared table cardinality.
   */
  static NodeGroupCollection open(
      String tableName, NodeTableStorage storage, int columnCount, long filePageCount) {
    List<NodeGroup> groups = new ArrayList<>(storage.nodeGroups().size());
    long previousGroupIndex = -1;
    for (NodeGroupMetadata metadata : storage.nodeGroups()) {
      if (metadata.groupIndex() != previousGroupIndex + 1) {
        throw new io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatException(
            tableName
                + ": node group index "
                + metadata.groupIndex()
                + " does not follow "
                + previousGroupIndex);
      }
      previousGroupIndex = metadata.groupIndex();
      groups.add(NodeGroup.open(tableName, metadata, columnCount, filePageCount));
    }
    long declared = storage.declaredCardinality();
    long actual = 0;
    for (NodeGroup group : groups) {
      actual += group.numRows();
    }
    if (actual != declared) {
      throw new io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatException(
          tableName
              + ": checkpointed groups hold "
              + actual
              + " rows but the table statistics declare "
              + declared);
    }
    return new NodeGroupCollection(groups);
  }
}
