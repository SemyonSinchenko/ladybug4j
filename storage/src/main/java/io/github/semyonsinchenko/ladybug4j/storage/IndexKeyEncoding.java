package io.github.semyonsinchenko.ladybug4j.storage;

import io.github.semyonsinchenko.ladybug4j.catalog.LogicalTypeFrame;
import io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatException;
import io.github.semyonsinchenko.ladybug4j.common.contract.NativeFormat.IndexKeyType;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.PhysicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalTypeUtils;

/**
 * The key encodings of stage-10 indexes, built from the contract's accepted index key types.
 *
 * <p>Keys are physically INT64, INT32, or STRING. A v0.21.1 {@code DATE} is physically INT32; an
 * INT32 key is the supported DATE key only when the catalog's key column is logically DATE, and is
 * otherwise the unsupported INT32 key. Any other code remains an unsupported key type and is marked
 * unavailable before index content is read.
 */
final class IndexKeyEncoding {

  /** The key value encoding the index codecs dispatch on. */
  enum KeyForm {
    INT64,
    INT32,
    STRING,
    /** A physical type the codecs do not encode; every codec rejects it. */
    OTHER
  }

  static final IndexKeyEncoding INT64 = accepted(IndexKeyType.INT64, KeyForm.INT64);
  static final IndexKeyEncoding DATE = accepted(IndexKeyType.DATE, KeyForm.INT32);
  static final IndexKeyEncoding STRING = accepted(IndexKeyType.STRING, KeyForm.STRING);

  private final int physicalCode;
  private final String displayName;
  private final int fixedWidth;
  private final KeyForm form;

  /** The accepted contract key type, or {@code null} for an unsupported key. */
  private final IndexKeyType keyType;

  private IndexKeyEncoding(
      int physicalCode, String displayName, int fixedWidth, KeyForm form, IndexKeyType keyType) {
    this.physicalCode = physicalCode;
    this.displayName = displayName;
    this.fixedWidth = fixedWidth;
    this.form = form;
    this.keyType = keyType;
  }

  private static IndexKeyEncoding accepted(IndexKeyType keyType, KeyForm form) {
    PhysicalTypeId physical = keyType.logicalType().physicalType();
    return new IndexKeyEncoding(
        physical.nativeCode(), keyType.name(), fixedWidthOf(physical.nativeCode()), form, keyType);
  }

  /**
   * The key type of a single-key index. {@code logicalDate} is whether the catalog's key column is
   * logically DATE; callers without one key column pass {@code false}.
   */
  static IndexKeyEncoding of(int physicalCode, boolean logicalDate) {
    PhysicalTypeId physical = LogicalTypeUtils.physicalOrNull(physicalCode);
    if (physical == PhysicalTypeId.INT64) {
      return INT64;
    }
    if (physical == PhysicalTypeId.INT32) {
      return logicalDate
          ? DATE
          : new IndexKeyEncoding(
              physicalCode, "INT32", PhysicalTypeId.INT32.width(), KeyForm.INT32, null);
    }
    if (physical == PhysicalTypeId.STRING) {
      return STRING;
    }
    return new IndexKeyEncoding(
        physicalCode,
        "TYPE<" + physicalCode + ">",
        fixedWidthOf(physicalCode),
        KeyForm.OTHER,
        null);
  }

  /** Whether {@code columnType}, which may be absent, is the logical DATE type. */
  static boolean isLogicalDate(LogicalTypeFrame columnType) {
    return columnType != null && columnType.logicalCode() == LogicalTypeId.DATE.nativeCode();
  }

  /**
   * The native fixed width of the physical type, or 0 when it has none or is unknown. INTERNAL_ID
   * is never a native hash-index key; its width serves only diagnostics.
   */
  private static int fixedWidthOf(int code) {
    PhysicalTypeId id = LogicalTypeUtils.physicalOrNull(code);
    return id == null || id.width() < 0 ? 0 : id.width();
  }

  int physicalCode() {
    return physicalCode;
  }

  KeyForm form() {
    return form;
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
    return keyType == IndexKeyType.DATE;
  }

  boolean isString() {
    return keyType == IndexKeyType.STRING;
  }

  /** Whether the key type is one of the contract's accepted index key types. */
  boolean isSupported() {
    return keyType != null;
  }

  boolean supportsNativeHash() {
    return keyType == IndexKeyType.INT64;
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
