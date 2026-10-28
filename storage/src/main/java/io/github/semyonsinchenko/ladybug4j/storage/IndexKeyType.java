package io.github.semyonsinchenko.ladybug4j.storage;

import io.github.semyonsinchenko.ladybug4j.catalog.LogicalTypeFrame;
import io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatException;
import io.github.semyonsinchenko.ladybug4j.common.compat.ser.SerializedLogicalType;

/**
 * The fixture-established physical key types of stage-10 indexes.
 *
 * <p>Native {@code PhysicalTypeID} codes: {@code INT64 = 2}, {@code INT32 = 3}, {@code STRING =
 * 20}. A v0.21.1 {@code DATE} is physically INT32; an INT32 key is the supported DATE key only when
 * the catalog's key column is logically DATE, and is otherwise the unsupported INT32 key. Any other
 * code remains an unsupported key type and is marked unavailable before index content is read.
 */
final class IndexKeyType {

  static final int PHYSICAL_INT64 = SerializedLogicalType.PHYSICAL_INT64;
  static final int PHYSICAL_INT32 = SerializedLogicalType.PHYSICAL_INT32;
  static final int PHYSICAL_STRING = SerializedLogicalType.PHYSICAL_STRING;

  /** Native {@code LogicalTypeID::DATE}. */
  private static final int LOGICAL_DATE = 34;

  static final IndexKeyType INT64 = new IndexKeyType(PHYSICAL_INT64, "INT64", 8, false, false);
  static final IndexKeyType DATE = new IndexKeyType(PHYSICAL_INT32, "DATE", 4, true, false);
  static final IndexKeyType STRING = new IndexKeyType(PHYSICAL_STRING, "STRING", 0, false, true);

  private final int physicalCode;
  private final String displayName;
  private final int fixedWidth;
  private final boolean date;
  private final boolean string;

  private IndexKeyType(
      int physicalCode, String displayName, int fixedWidth, boolean date, boolean string) {
    this.physicalCode = physicalCode;
    this.displayName = displayName;
    this.fixedWidth = fixedWidth;
    this.date = date;
    this.string = string;
  }

  /**
   * The key type of a single-key index. {@code logicalDate} is whether the catalog's key column is
   * logically DATE; callers without one key column pass {@code false}.
   */
  static IndexKeyType of(int physicalCode, boolean logicalDate) {
    return switch (physicalCode) {
      case PHYSICAL_INT64 -> INT64;
      case PHYSICAL_INT32 ->
          logicalDate ? DATE : new IndexKeyType(PHYSICAL_INT32, "INT32", 4, false, false);
      case PHYSICAL_STRING -> STRING;
      default ->
          new IndexKeyType(
              physicalCode, "TYPE<" + physicalCode + ">", fixedWidthOf(physicalCode), false, false);
    };
  }

  /** Whether {@code columnType}, which may be absent, is the logical DATE type. */
  static boolean isLogicalDate(LogicalTypeFrame columnType) {
    return columnType != null && columnType.logicalCode() == LOGICAL_DATE;
  }

  private static int fixedWidthOf(int code) {
    return switch (code) {
      case 1, 5, 9 -> 1;
      case 4, 8 -> 2;
      case 3, 7, 12 -> 4;
      case 2, 6, 11 -> 8;
      // INTERNAL_ID (14) is never a native hash-index key; its width serves only diagnostics.
      case 10, 14, 17 -> 16;
      default -> 0;
    };
  }

  int physicalCode() {
    return physicalCode;
  }

  String displayName() {
    return displayName;
  }

  int fixedWidth() {
    return fixedWidth;
  }

  boolean isFixedWidth() {
    return fixedWidth > 0;
  }

  boolean isDate() {
    return date;
  }

  boolean isString() {
    return string;
  }

  boolean isSupported() {
    return this == INT64 || this == DATE || this == STRING;
  }

  boolean supportsNativeHash() {
    return this == INT64;
  }

  boolean supportsNativeArt() {
    return isSupported();
  }

  boolean supportsRebuild() {
    return isSupported();
  }

  /** Rejects an index declaration whose key type is outside the accepted fixture matrix. */
  void requireSupported(String indexName) {
    if (!isSupported()) {
      throw new FormatException(
          "index " + indexName + " declares unsupported key type " + displayName);
    }
  }
}
