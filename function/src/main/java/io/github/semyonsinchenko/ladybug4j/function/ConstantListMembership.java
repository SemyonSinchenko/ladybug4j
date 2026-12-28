package io.github.semyonsinchenko.ladybug4j.function;

import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import java.util.EnumSet;
import java.util.Set;

/**
 * {@code x IN [c1, ..., cn]} over non-null constants as {@code x = c1 OR ... OR x = cn}: both are
 * null exactly when {@code x} is null and true exactly when a constant equals {@code x}. The binder
 * rewrites a short list this way for every backend; a generated stage lowers a longer one this way
 * too, where the comparisons fuse into one loop.
 */
public final class ConstantListMembership {
  private ConstantListMembership() {}

  /** The most constants the binder rewrites into comparisons. */
  public static final int SHORT_LIST_ELEMENTS = 8;

  /** The most constants a generated stage lowers into comparisons. */
  public static final int FUSED_LIST_ELEMENTS = 16;

  /**
   * Element types whose {@code =} is exactly {@code LIST_CONTAINS}'s element comparison. Floating
   * types are left out: their equality and the list's comparison may treat NaN and signed zeros
   * differently.
   */
  private static final Set<LogicalTypeId> EQUALITY_ELEMENTS =
      EnumSet.of(
          LogicalTypeId.BOOL,
          LogicalTypeId.INT64,
          LogicalTypeId.INT32,
          LogicalTypeId.INT16,
          LogicalTypeId.INT8,
          LogicalTypeId.UINT64,
          LogicalTypeId.UINT32,
          LogicalTypeId.UINT16,
          LogicalTypeId.UINT8,
          LogicalTypeId.SERIAL,
          LogicalTypeId.DATE,
          LogicalTypeId.STRING);

  /** Whether constants of {@code type} may be compared one by one. */
  public static boolean comparesByEquality(LogicalTypeId type) {
    return EQUALITY_ELEMENTS.contains(type);
  }
}
