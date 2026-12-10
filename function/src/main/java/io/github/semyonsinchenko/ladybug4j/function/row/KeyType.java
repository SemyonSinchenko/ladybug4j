package io.github.semyonsinchenko.ladybug4j.function.row;

import io.github.semyonsinchenko.ladybug4j.common.contract.Types.PhysicalTypeId;

/**
 * The key types a hash key can have, each with its value form and physical type. This is the one
 * switch that decides which physical types can be keys: every other per-type dispatch over keys
 * switches over this closed set or over {@link ValueForm}, so the list of rejected physical types
 * exists once.
 *
 * <p>Lifetime: immutable metadata ({@code IMMUTABLE_PLAN}); no state, no buffers.
 */
public enum KeyType {
  BOOL(ValueForm.BOOLEAN, PhysicalTypeId.BOOL),
  INT8(ValueForm.FIXED_1, PhysicalTypeId.INT8),
  INT16(ValueForm.FIXED_2, PhysicalTypeId.INT16),
  INT32(ValueForm.FIXED_4, PhysicalTypeId.INT32),
  INT64(ValueForm.FIXED_8, PhysicalTypeId.INT64),
  UINT8(ValueForm.FIXED_1, PhysicalTypeId.UINT8),
  UINT16(ValueForm.FIXED_2, PhysicalTypeId.UINT16),
  UINT32(ValueForm.FIXED_4, PhysicalTypeId.UINT32),
  UINT64(ValueForm.FIXED_8, PhysicalTypeId.UINT64),
  /** Change 123: two words, compared and hashed word by word; a 128-bit decimal included. */
  INT128(ValueForm.FIXED_16, PhysicalTypeId.INT128),
  UINT128(ValueForm.FIXED_16, PhysicalTypeId.UINT128),
  /**
   * Change 144: 16 native bytes that compare and hash by the normalized interval rule, never as raw
   * words, so every dispatch names this type although its value form is {@code FIXED_16}.
   */
  INTERVAL(ValueForm.FIXED_16, PhysicalTypeId.INTERVAL),
  FLOAT(ValueForm.FIXED_4, PhysicalTypeId.FLOAT),
  DOUBLE(ValueForm.FIXED_8, PhysicalTypeId.DOUBLE),
  STRING(ValueForm.UTF8, PhysicalTypeId.STRING),
  INTERNAL_ID(ValueForm.INTERNAL_ID, PhysicalTypeId.INTERNAL_ID);

  private final ValueForm form;
  private final PhysicalTypeId physicalType;

  KeyType(ValueForm form, PhysicalTypeId physicalType) {
    this.form = form;
    this.physicalType = physicalType;
  }

  /** The row value form of a key of this type. */
  public ValueForm form() {
    return form;
  }

  /** The physical type of a key of this type. */
  public PhysicalTypeId physicalType() {
    return physicalType;
  }

  /**
   * The key type of {@code type}, or {@code null} when a key cannot have that physical type.
   *
   * <p>This is the only switch over {@link PhysicalTypeId} that decides key admission.
   */
  public static KeyType ofOrNull(PhysicalTypeId type) {
    return switch (type) {
      case BOOL -> BOOL;
      case INT8 -> INT8;
      case INT16 -> INT16;
      case INT32 -> INT32;
      case INT64 -> INT64;
      case UINT8 -> UINT8;
      case UINT16 -> UINT16;
      case UINT32 -> UINT32;
      case UINT64 -> UINT64;
      case INT128 -> INT128;
      case UINT128 -> UINT128;
      case INTERVAL -> INTERVAL;
      case FLOAT -> FLOAT;
      case DOUBLE -> DOUBLE;
      // Native stores, compares and hashes JSON as a string (change 158).
      case STRING, JSON -> STRING;
      case INTERNAL_ID -> INTERNAL_ID;
      case ANY, ALP_EXCEPTION_FLOAT, ALP_EXCEPTION_DOUBLE, LIST, ARRAY, STRUCT, POINTER -> null;
    };
  }

  /**
   * The key type of {@code type}.
   *
   * @throws IllegalArgumentException when a key cannot have that physical type
   */
  public static KeyType of(PhysicalTypeId type) {
    KeyType key = ofOrNull(type);
    if (key == null) {
      throw new IllegalArgumentException("no key type for physical type " + type);
    }
    return key;
  }
}
