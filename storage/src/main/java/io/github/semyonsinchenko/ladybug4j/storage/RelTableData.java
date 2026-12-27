package io.github.semyonsinchenko.ladybug4j.storage;

import io.github.semyonsinchenko.ladybug4j.catalog.LogicalTypeFrame;
import io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatException;
import io.github.semyonsinchenko.ladybug4j.common.contract.NativeFormat;
import io.github.semyonsinchenko.ladybug4j.storage.model.RelDirection;
import java.util.ArrayList;
import java.util.List;

/**
 * One persisted direction of one inner relationship table: the bound/neighbor node tables, the
 * column layout, and the checkpointed CSR node groups. Package-private; callers use {@link
 * RelTable} and {@link RelTableScanState}.
 *
 * <p>Lifetime: derived metadata of one open table ({@code EXECUTION_GLOBAL}); owns no buffers.
 */
final class RelTableData {

  private final String tableName;
  private final RelDirection direction;
  private final long srcTableId;
  private final long dstTableId;
  private final long neighborTableId;
  private final long relTableId;
  private final long nextRelOffset;
  private final int multiplicityCode;
  private final List<CsrGroup> groups;

  private RelTableData(
      String tableName,
      RelDirection direction,
      long srcTableId,
      long dstTableId,
      long neighborTableId,
      long relTableId,
      long nextRelOffset,
      int multiplicityCode,
      List<CsrGroup> groups) {
    this.tableName = tableName;
    this.direction = direction;
    this.srcTableId = srcTableId;
    this.dstTableId = dstTableId;
    this.neighborTableId = neighborTableId;
    this.relTableId = relTableId;
    this.nextRelOffset = nextRelOffset;
    this.multiplicityCode = multiplicityCode;
    this.groups = List.copyOf(groups);
  }

  static RelTableData open(
      String tableName,
      RelDirection direction,
      StorageMetadata.InnerRelStorage inner,
      StorageMetadata.RelDirectionStorage storage,
      int columnCount,
      BufferManager cache) {
    if (inner.nextRelOffset() < 0) {
      throw new FormatException(
          inner.sourceLocation()
              + ": "
              + tableName
              + " "
              + direction.lowerName()
              + ": next relationship offset "
              + Long.toUnsignedString(inner.nextRelOffset())
              + " has the high bit set and is not a valid signed offset range");
    }
    List<CsrGroup> groups = new ArrayList<>();
    long expectedGroup = 0;
    for (StorageMetadata.NodeGroupMetadata group : storage.nodeGroups()) {
      if (group.groupIndex() != expectedGroup) {
        throw new FormatException(
            group.sourceLocation()
                + ": "
                + tableName
                + " "
                + direction.lowerName()
                + ": CSR group index "
                + group.groupIndex()
                + " does not follow "
                + (expectedGroup - 1));
      }
      expectedGroup++;
      groups.add(CsrGroup.open(tableName, direction, group, columnCount, cache));
    }
    long neighborTableId = direction.neighborTableId(inner.srcTableId(), inner.dstTableId());
    int multiplicity =
        direction == RelDirection.FWD ? inner.dstMultiplicityCode() : inner.srcMultiplicityCode();
    return new RelTableData(
        tableName,
        direction,
        inner.srcTableId(),
        inner.dstTableId(),
        neighborTableId,
        inner.relTableId(),
        inner.nextRelOffset(),
        multiplicity,
        groups);
  }

  String tableName() {
    return tableName;
  }

  RelDirection direction() {
    return direction;
  }

  long boundTableId() {
    return direction.boundTableId(srcTableId, dstTableId);
  }

  long neighborTableId() {
    return neighborTableId;
  }

  long relTableId() {
    return relTableId;
  }

  long nextRelOffset() {
    return nextRelOffset;
  }

  int multiplicityCode() {
    return multiplicityCode;
  }

  List<CsrGroup> groups() {
    return groups;
  }

  CsrGroup groupFor(long nodeOffset) {
    long groupIndex = nodeOffset / NativeFormat.NODE_GROUP_SIZE;
    if (groupIndex < 0 || groupIndex >= groups.size()) {
      return null;
    }
    return groups.get((int) groupIndex);
  }

  /** Validates every decoded relationship column segment against the catalog column definitions. */
  static void validateColumnTypes(
      String tableName, List<CsrGroup> groups, LogicalTypeFrame[] columnTypes) {
    for (CsrGroup group : groups) {
      if (group.isEmpty()) {
        continue;
      }
      List<StorageMetadata.ColumnChunk> chunks = group.chunks();
      if (chunks.size() != columnTypes.length) {
        throw new FormatException(
            tableName + " group " + group.groupIndex() + ": column count differs");
      }
      for (int columnId = 0; columnId < chunks.size(); columnId++) {
        LogicalTypeFrame expected = columnTypes[columnId];
        for (StorageMetadata.ColumnChunkData segment : chunks.get(columnId).segments()) {
          LogicalTypeFrame actual = segment.dataType();
          if (columnId == 0) {
            if (actual.logicalCode() != 42 || actual.physicalCode() != 14) {
              throw new FormatException(
                  segment.sourceLocation()
                      + ": relationship table "
                      + tableName
                      + " group "
                      + group.groupIndex()
                      + ": neighbor column is not INTERNAL_ID");
            }
          } else if (actual.logicalCode() != expected.logicalCode()
              || actual.physicalCode() != expected.physicalCode()) {
            throw new FormatException(
                segment.sourceLocation()
                    + ": relationship table "
                    + tableName
                    + " group "
                    + group.groupIndex()
                    + " column "
                    + columnId
                    + ": stored "
                    + actual
                    + " does not match catalog "
                    + expected);
          }
        }
      }
    }
  }
}
