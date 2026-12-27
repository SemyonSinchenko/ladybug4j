package io.github.semyonsinchenko.ladybug4j.catalog;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.SerializedLogicalType;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.common.types.internal.LogicalTypeUtils;
import java.util.Objects;

/**
 * One decoded version-49 {@code LogicalType} frame: the serialized identity (logical type code,
 * physical type code, category code) and the complete {@link LogicalType} the frame declares,
 * including its decoded extra type information. The frame is metadata only: nothing here claims
 * value-level or scan support.
 *
 * <p>Delivered scope: every internal-category type decodes, including the parameterized {@code
 * DECIMAL}, {@code LIST}, {@code ARRAY}, {@code STRUCT}, {@code MAP}, and {@code UNION}
 * declarations, recursively. Columns of parameterized types stay unsupported for scanning and
 * binding. Value-level decoding (including {@code DATE} literals) stays with the engine's
 * serialized-type vocabulary, so {@link #isValueSupported()} reports the frame-level truth.
 * User-defined and extension categories never decode: the reader rejects them through the stable
 * placeholder with the entry name and a bounded byte range.
 *
 * <p>The identity is kept as its three codes, not as the engine's serialized-type record, so the
 * catalog model names no serialization type.
 *
 * <p>Lifetime: immutable metadata ({@code IMMUTABLE_PLAN}).
 */
public record LogicalTypeFrame(
    int logicalCode, int physicalCode, int categoryCode, LogicalType type) {

  public LogicalTypeFrame {
    Objects.requireNonNull(type, "type");
    if (type.id().nativeCode() != logicalCode) {
      throw new IllegalArgumentException(
          "type " + type + " does not match logical type code " + logicalCode);
    }
  }

  /** A frame of a type without extra information, such as a synthesized or test column type. */
  public static LogicalTypeFrame scalar(int logicalCode, int physicalCode, int categoryCode) {
    return new LogicalTypeFrame(
        logicalCode,
        physicalCode,
        categoryCode,
        LogicalType.of(LogicalTypeUtils.logicalByCode(logicalCode)));
  }

  /** The stable category name of the frame ({@code INTERNAL} or {@code UDT}). */
  public String categoryName() {
    return identity().categoryName();
  }

  /** The native name of the logical type code, or an unknown-code rendering. */
  public String logicalName() {
    return identity().logicalName();
  }

  /** The native name of the physical type code, or an unknown-code rendering. */
  public String physicalName() {
    return identity().physicalName();
  }

  /**
   * Whether the shared W0 value vocabulary materializes values of the type; only {@code INT64} and
   * {@code STRING} do. Column scans decide by the contract type table instead, so a type that is
   * value-unsupported here, such as {@code DATE} or {@code TIMESTAMP}, may still be scanned.
   */
  public boolean isValueSupported() {
    return identity().decodableValueBody();
  }

  private SerializedLogicalType identity() {
    return new SerializedLogicalType(logicalCode, physicalCode, categoryCode);
  }

  /**
   * Compact stable rendering: {@code LOGICAL(PHYSICAL)} for a type without extra information, such
   * as {@code STRING(STRING)}, and the native type name otherwise, such as {@code DECIMAL(18, 3)}.
   */
  @Override
  public String toString() {
    if (type.extraTypeInfo() == LogicalType.None.NONE) {
      return identity().toString();
    }
    return type.toString();
  }
}
