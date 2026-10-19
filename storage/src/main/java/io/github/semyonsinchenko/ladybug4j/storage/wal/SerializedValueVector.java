package io.github.semyonsinchenko.ladybug4j.storage.wal;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.SerializedLogicalType;
import java.util.List;

/**
 * The format-layer model of one serialized native value vector ({@code ValueVector::serialize}):
 * the serialized logical type, the value count, the per-position validity, and - when the logical
 * type is W0-decodable - the decoded primitive values. The model owns no execution buffer, no Arrow
 * memory, no storage lease, and never constructs an execution {@code ValueVector}.
 *
 * <p>When the vector's logical type is not decodable (nested, extension, or otherwise unestablished
 * value bodies), {@code decoded} is false and the vector stays a typed bounded opaque descriptor:
 * the exact artifact range of the value region is preserved with the type identity and no content
 * interpretation.
 *
 * <p>Lifetime: immutable metadata over one bounded record payload ({@code IMMUTABLE_PLAN}); the
 * null-flag array is cloned on input and never aliased.
 */
public record SerializedValueVector(
    SerializedLogicalType logicalType,
    long numValues,
    boolean[] nullFlags,
    List<SerializedValue> values,
    long valueRegionStart,
    long valueRegionEnd,
    boolean decoded) {

  public SerializedValueVector {
    nullFlags = nullFlags == null ? new boolean[0] : nullFlags.clone();
    values = List.copyOf(values);
  }

  /** Returns a defensive copy of the native per-position null flags. */
  @Override
  public boolean[] nullFlags() {
    return nullFlags.clone();
  }

  /** One decoded serialized value: its repeated logical type, validity, and primitive payload. */
  public record SerializedValue(SerializedLogicalType logicalType, boolean isNull, Object value) {

    /** The value as a report string; {@code null} values render as {@code NULL}. */
    @Override
    public String toString() {
      return isNull ? "NULL" : String.valueOf(value);
    }
  }

  /** Whether every value position is valid (no nulls). */
  public boolean allValid() {
    for (boolean flag : nullFlags) {
      if (flag) {
        return false;
      }
    }
    return true;
  }
}
