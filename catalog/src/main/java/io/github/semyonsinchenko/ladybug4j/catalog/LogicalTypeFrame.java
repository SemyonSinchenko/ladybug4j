package io.github.semyonsinchenko.ladybug4j.catalog;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.SerializedLogicalType;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalTypeUtils;
import java.util.Objects;

/**
 * One decoded version-49 {@code LogicalType} frame: the shared {@link SerializedLogicalType}
 * identity (logical type ID, physical type ID, category) and the complete {@link LogicalType} the
 * frame declares, including its decoded extra type information. The frame is metadata only: nothing
 * here claims value-level or scan support.
 *
 * <p>Delivered scope: every internal-category type decodes, including the parameterized {@code
 * DECIMAL}, {@code LIST}, {@code ARRAY}, {@code STRUCT}, {@code MAP}, and {@code UNION}
 * declarations, recursively. Columns of parameterized types stay unsupported for scanning and
 * binding. Value-level decoding (including {@code DATE} literals) stays with the shared stage-04
 * serialized-type vocabulary ({@link SerializedLogicalType#decodableValueBody()}), so {@link
 * #isValueSupported()} reports the frame-level truth. User-defined and extension categories never
 * decode: the reader rejects them through the stable placeholder with the entry name and a bounded
 * byte range.
 *
 * <p>Lifetime: immutable metadata ({@code IMMUTABLE_PLAN}).
 */
public record LogicalTypeFrame(SerializedLogicalType identity, LogicalType type) {

  public LogicalTypeFrame {
    Objects.requireNonNull(identity, "identity");
    Objects.requireNonNull(type, "type");
    if (type.id().nativeCode() != identity.logicalCode()) {
      throw new IllegalArgumentException(
          "type " + type + " does not match logical type code " + identity.logicalCode());
    }
  }

  /** A frame of a type without extra information, such as a synthesized or test column type. */
  public static LogicalTypeFrame scalar(SerializedLogicalType identity) {
    return new LogicalTypeFrame(
        identity, LogicalType.of(LogicalTypeUtils.logicalByCode(identity.logicalCode())));
  }

  /** The physical type code of the frame. */
  public int physicalCode() {
    return identity.physicalCode();
  }

  /** The logical type code of the frame. */
  public int logicalCode() {
    return identity.logicalCode();
  }

  /** The type category code of the frame ({@code 0} internal, {@code 1} user-defined). */
  public int categoryCode() {
    return identity.categoryCode();
  }

  /** The stable category name of the frame ({@code INTERNAL} or {@code UDT}). */
  public String categoryName() {
    return identity.categoryName();
  }

  /**
   * Whether the shared W0 value vocabulary materializes values of the type; only {@code INT64} and
   * {@code STRING} do. Column scans decide by the contract type table instead, so a type that is
   * value-unsupported here, such as {@code DATE} or {@code TIMESTAMP}, may still be scanned.
   */
  public boolean isValueSupported() {
    return identity.decodableValueBody();
  }

  /**
   * Compact stable rendering: {@code LOGICAL(PHYSICAL)} for a type without extra information, such
   * as {@code STRING(STRING)}, and the native type name otherwise, such as {@code DECIMAL(18, 3)}.
   */
  @Override
  public String toString() {
    if (type.extraTypeInfo() == LogicalType.None.NONE) {
      return identity.toString();
    }
    return type.toString();
  }
}
