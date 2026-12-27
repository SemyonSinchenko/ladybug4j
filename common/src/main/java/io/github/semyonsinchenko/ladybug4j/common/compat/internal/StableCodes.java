package io.github.semyonsinchenko.ladybug4j.common.compat.internal;

import io.github.semyonsinchenko.ladybug4j.common.compat.StableCode;
import java.util.Arrays;

/**
 * Lookup helpers for {@link StableCode} enums. Lookups scan declared explicit values, so enum
 * declaration order can never change identity.
 */
public final class StableCodes {

  private StableCodes() {}

  /** Returns the constant of {@code type} whose stable code is {@code code}. */
  public static <E extends Enum<E> & StableCode> E byCode(Class<E> type, int code) {
    for (E constant : type.getEnumConstants()) {
      if (constant.stableCode() == code) {
        return constant;
      }
    }
    throw new IllegalArgumentException(
        "no " + type.getSimpleName() + " constant with stable code " + code);
  }

  /** Returns the constant of {@code type} whose stable name is {@code name}. */
  public static <E extends Enum<E> & StableCode> E byName(Class<E> type, String name) {
    for (E constant : type.getEnumConstants()) {
      if (constant.stableName().equals(name)) {
        return constant;
      }
    }
    throw new IllegalArgumentException(
        "no "
            + type.getSimpleName()
            + " constant with stable name "
            + name
            + "; declared: "
            + Arrays.stream(type.getEnumConstants()).map(StableCode::stableName).toList());
  }
}
