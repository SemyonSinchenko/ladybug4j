package io.github.semyonsinchenko.ladybug4j.common.types;

import io.github.semyonsinchenko.ladybug4j.common.contract.Limits;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.TypeSupport;

/**
 * Recursive support admission of complete logical types, resolved per schema rather than per parent
 * type ID. A {@code LIST} or {@code ARRAY} support row describes the container only: its
 * descendants are admitted by their own rows, so a parent row never promotes a child.
 *
 * <ul>
 *   <li><b>Query</b>: a scalar of class {@code QUERY}, or a {@code LIST}/{@code ARRAY} whose every
 *       descendant is a {@code LIST}, an {@code ARRAY}, or a {@code QUERY} scalar.
 *   <li><b>Storage</b>: a scalar of class {@code QUERY} or {@code SCAN}, or a {@code LIST}/{@code
 *       ARRAY} whose every descendant is a {@code LIST}, an {@code ARRAY}, or such a scalar. A
 *       {@code SCAN} leaf inside a list stays scan-only: the list decodes but no query takes it.
 * </ul>
 *
 * <p>{@code STRUCT}, {@code MAP}, {@code UNION}, graph and extension types, decimals, and {@code
 * RESULT}-only leaves are never admitted below a list, and nesting deeper than {@link
 * Limits#MAX_NESTING_DEPTH} or an array wider than the int32 range is never admitted. Key and
 * ordering admission are separate: they are the function layer's key shapes.
 *
 * <p>Lifetime: stateless utility.
 */
public final class TypeAdmission {

  private TypeAdmission() {}

  /** Whether queries may bind, evaluate, and return {@code type}. */
  public static boolean isQueryAdmitted(LogicalType type) {
    return firstRejected(type, false) == null;
  }

  /** Whether native storage of {@code type} decodes into vectors. */
  public static boolean isStorageReadable(LogicalType type) {
    return firstRejected(type, true) == null;
  }

  /**
   * The outermost descendant of {@code type}, {@code type} itself included, that queries cannot
   * take, or {@code null} when {@code type} is query-admitted.
   */
  public static LogicalType firstNonQuery(LogicalType type) {
    return firstRejected(type, false);
  }

  /**
   * The outermost descendant of {@code type} that storage cannot decode, or {@code null} when
   * {@code type} is storage-readable.
   */
  public static LogicalType firstNonReadable(LogicalType type) {
    return firstRejected(type, true);
  }

  /** Iterative over the single child chain of lists and arrays; depth-bounded. */
  private static LogicalType firstRejected(LogicalType type, boolean storage) {
    LogicalType current = type;
    for (int depth = 0; depth <= Limits.MAX_NESTING_DEPTH; depth++) {
      switch (current.extraTypeInfo()) {
        case LogicalType.ListTypeInfo list -> {
          if (current.id() != LogicalTypeId.LIST) {
            return current;
          }
          current = list.child();
        }
        case LogicalType.ArrayTypeInfo array -> {
          if (array.numElements() > Integer.MAX_VALUE) {
            return current;
          }
          current = array.child();
        }
        case LogicalType.None none -> {
          TypeSupport support = current.id().support();
          boolean admitted =
              support == TypeSupport.QUERY || (storage && support == TypeSupport.SCAN);
          return admitted
                  && current.id() != LogicalTypeId.LIST
                  && current.id() != LogicalTypeId.ARRAY
              ? null
              : current;
        }
        case LogicalType.StructTypeInfo struct -> {
          return current;
        }
        case LogicalType.DecimalTypeInfo decimal -> {
          return current;
        }
      }
    }
    return type;
  }
}
