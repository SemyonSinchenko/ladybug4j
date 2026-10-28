package io.github.semyonsinchenko.ladybug4j.storage;

import io.github.semyonsinchenko.ladybug4j.catalog.LogicalTypeFrame;
import io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatException;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.PhysicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalTypeUtils;

/**
 * The fixture-established physical key types of stage-10 indexes.
 *
 * <p>Keys are physically INT64, INT32, or STRING. A v0.21.1 {@code DATE} is physically INT32; an
 * INT32 key is the supported DATE key only when the catalog's key column is logically DATE, and is
 * otherwise the unsupported INT32 key. Any other code remains an unsupported key type and is marked
 * unavailable before index content is read.
 */
final class IndexKeyType {

  /** The key value encoding the index codecs dispatch on. */
  enum KeyForm {
    INT64,
    INT32,
    STRING,
    /** A physical type the codecs do not encode; every codec rejects it. */
    OTHER
  }

  static final IndexKeyType INT64 = fixed(PhysicalTypeId.INT64, "INT64", KeyForm.INT64, false);
  static final IndexKeyType DATE = fixed(PhysicalTypeId.INT32, "DATE", KeyForm.INT32, true);
  static final IndexKeyType STRING =
      new IndexKeyType(
          PhysicalTypeId.STRING.nativeCode(), "STRING", 0, KeyForm.STRING, false, true);

  private final int physicalCode;
  private final String displayName;
  private final int fixedWidth;
  private final KeyForm form;
  private final boolean date;
  private final boolean string;

  private IndexKeyType(
      int physicalCode,
      String displayName,
      int fixedWidth,
      KeyForm form,
      boolean date,
      boolean string) {
    this.physicalCode = physicalCode;
    this.displayName = displayName;
    this.fixedWidth = fixedWidth;
    this.form = form;
    this.date = date;
    this.string = string;
  }

  private static IndexKeyType fixed(
      PhysicalTypeId physical, String displayName, KeyForm form, boolean date) {
    return new IndexKeyType(
        physical.nativeCode(), displayName, physical.width(), form, date, false);
  }

  /**
   * The key type of a single-key index. {@code logicalDate} is whether the catalog's key column is
   * logically DATE; callers without one key column pass {@code false}.
   */
  static IndexKeyType of(int physicalCode, boolean logicalDate) {
    PhysicalTypeId physical = LogicalTypeUtils.physicalOrNull(physicalCode);
    if (physical == PhysicalTypeId.INT64) {
      return INT64;
    }
    if (physical == PhysicalTypeId.INT32) {
      return logicalDate ? DATE : fixed(PhysicalTypeId.INT32, "INT32", KeyForm.INT32, false);
    }
    if (physical == PhysicalTypeId.STRING) {
      return STRING;
    }
    return new IndexKeyType(
        physicalCode,
        "TYPE<" + physicalCode + ">",
        fixedWidthOf(physicalCode),
        KeyForm.OTHER,
        false,
        false);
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
