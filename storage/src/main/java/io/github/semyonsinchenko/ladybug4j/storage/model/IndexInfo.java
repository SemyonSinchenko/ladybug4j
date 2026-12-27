package io.github.semyonsinchenko.ladybug4j.storage.model;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatException;
import java.util.List;

/**
 * The native {@code IndexInfo} declaration of one persisted index: user-visible name, index type,
 * target table, indexed column IDs, physical key-type codes, and primary/builtin flags.
 *
 * <p>This record is pure immutable metadata. It does not claim that the index content can be read;
 * {@link IndexDescriptor} carries the capability and access-path facts.
 *
 * <p>Native counterpart: {@code IndexInfo} in {@code src/include/storage/index/index.h}. The
 * serialized field order is name, type, table ID, column IDs, key data types, primary flag, builtin
 * flag.
 */
public record IndexInfo(
    String name,
    String indexType,
    long tableId,
    List<Integer> columnIds,
    List<Integer> keyDataTypeCodes,
    boolean primary,
    boolean builtin) {

  public IndexInfo {
    if (name == null || name.isBlank()) {
      throw new FormatException("index name is empty");
    }
    if (indexType == null || indexType.isBlank()) {
      throw new FormatException("index " + name + " has an empty type");
    }
    columnIds = List.copyOf(columnIds);
    keyDataTypeCodes = List.copyOf(keyDataTypeCodes);
    if (columnIds.isEmpty() || keyDataTypeCodes.isEmpty()) {
      throw new FormatException("index " + name + " declares no indexed columns or key types");
    }
    for (int columnId : columnIds) {
      if (columnId < 0) {
        throw new FormatException("index " + name + " declares negative column " + columnId);
      }
    }
    for (int code : keyDataTypeCodes) {
      if (code < 0 || code > 255) {
        throw new FormatException(
            "index " + name + " declares physical key type code outside 0..255: " + code);
      }
    }
  }

  /** Whether the declaration has exactly one indexed column and one key type. */
  public boolean isSingleKey() {
    return columnIds.size() == 1 && keyDataTypeCodes.size() == 1;
  }

  /** The single physical key-type code. */
  public int keyTypeCode() {
    if (!isSingleKey()) {
      throw new IllegalStateException("index " + name + " is not single-key");
    }
    return keyDataTypeCodes.get(0);
  }

  /** The single indexed column ID. */
  public int columnId() {
    if (!isSingleKey()) {
      throw new IllegalStateException("index " + name + " is not single-key");
    }
    return columnIds.get(0);
  }
}
