package io.github.semyonsinchenko.ladybug4j.catalog;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.SerializedLogicalType;

/**
 * One decoded version-47 {@code LogicalType} frame: the shared {@link SerializedLogicalType}
 * identity (logical type ID, physical type ID, category) plus the extra-type-info bytes the frame
 * carries. The frame is metadata only: nothing here claims value-level support.
 *
 * <p>Delivered scope: the benchmark types {@code INT64}, {@code STRING}, and {@code DATE} decode as
 * concrete metadata-only types; {@code TIMESTAMP} parses with explicit value-unsupported status;
 * and fully bounded scalar extras (decimal precision and scale) are preserved as opaque named
 * fields. Value-level decoding (including {@code DATE} literals) stays with the shared stage-04
 * serialized-type vocabulary ({@link SerializedLogicalType#decodableValueBody()}), so {@link
 * #isValueSupported()} reports the frame-level truth: only {@code INT64} and {@code STRING} bodies
 * materialize this stage. Nested list/array/struct frames, user-defined categories, and extension
 * categories never decode: the reader rejects them through the stable placeholders with the entry
 * name and a bounded byte range, because their grammar depends on child-type decoding no stage-06
 * consumer needs.
 *
 * <p>Lifetime: immutable metadata ({@code IMMUTABLE_PLAN}).
 */
public record LogicalTypeFrame(SerializedLogicalType identity, ExtraTypeInfo extraTypeInfo) {

  /** The variant shapes of source-confirmed, fully bounded extra type information. */
  public sealed interface ExtraTypeInfo {
    /** Marker for the absent extra-info section. */
    enum None implements ExtraTypeInfo {
      /** The single absent-section value. */
      NONE
    }

    /**
     * Decimal precision and scale preserved as bounded, uninterpreted metadata. The fields name the
     * two source-confirmed {@code uint32} values; no decimal semantics are implemented.
     */
    record DecimalOpaque(int precision, int scale) implements ExtraTypeInfo {}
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
   * Whether this reader materializes values of the type. {@code TIMESTAMP} and {@code JSON} decode
   * as frames but stay value-unsupported this stage.
   */
  public boolean isValueSupported() {
    return identity.decodableValueBody();
  }

  /** Compact stable rendering, e.g. {@code STRING(STRING)} or {@code DECIMAL(18,3)}. */
  @Override
  public String toString() {
    if (extraTypeInfo instanceof ExtraTypeInfo.DecimalOpaque decimal) {
      return identity.logicalName() + "(" + decimal.precision() + "," + decimal.scale() + ")";
    }
    return identity.toString();
  }
}
