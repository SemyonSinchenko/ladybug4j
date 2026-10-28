package io.github.semyonsinchenko.ladybug4j.storage;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatException;

/**
 * Native {@code IndexConstraintType}: whether an index enforces a unique primary key or indexes a
 * non-unique secondary key.
 *
 * <p>Native counterpart: {@code src/include/storage/index/index.h}. The numeric code is the pinned
 * v0.21.1 wire value; Java code never relies on enum ordinals.
 */
public enum IndexConstraintType {
  PRIMARY(0),
  SECONDARY_NON_UNIQUE(1);

  private final int nativeCode;

  IndexConstraintType(int nativeCode) {
    this.nativeCode = nativeCode;
  }

  /** The pinned native wire code. */
  public int nativeCode() {
    return nativeCode;
  }

  /** Resolves a native code, rejecting unknown values. */
  public static IndexConstraintType fromNativeCode(int code) {
    return switch (code) {
      case 0 -> PRIMARY;
      case 1 -> SECONDARY_NON_UNIQUE;
      default -> throw new FormatException("unknown index constraint type code " + code);
    };
  }
}
