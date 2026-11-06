package io.github.semyonsinchenko.ladybug4j.common.types;

import io.github.semyonsinchenko.ladybug4j.common.contract.Limits;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.TypeSupport;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;

/**
 * Recursive support admission of complete logical types, resolved per schema rather than per parent
 * type ID. A {@code LIST}, {@code ARRAY}, {@code STRUCT}, {@code MAP} or {@code UNION} support row
 * describes the container only: its descendants are admitted by their own rows, so a parent row
 * never promotes or demotes a child.
 *
 * <ul>
 *   <li><b>Query</b>: every descendant is a {@code LIST}, {@code ARRAY}, {@code STRUCT}, {@code
 *       MAP}, {@code UNION}, or a scalar of class {@code QUERY}.
 *   <li><b>Storage</b>: every descendant is one of those containers, or a scalar of class {@code
 *       QUERY} or {@code SCAN}. A {@code SCAN} leaf inside a nested type stays scan-only: the
 *       column decodes but no query takes it.
 * </ul>
 *
 * <p>Structural rules, checked before any allocation: a {@code STRUCT} has at least one field, a
 * {@code UNION} has one to {@link VectorLayout#MAX_UNION_MEMBERS} members, and nesting is at most
 * {@link Limits#MAX_NESTING_DEPTH} edges deep (a scalar has depth zero). A union's leading {@code
 * tag} field is metadata, not a member, and is skipped. Graph ({@code NODE}, {@code REL}, {@code
 * RECURSIVE_REL}), {@code DECIMAL}, {@code RESULT}-only ({@code INT128}) and every other non-leaf
 * support class are rejected.
 *
 * <p>Key and ordering admission are separate: they are the function layer's key shapes.
 *
 * <p>Lifetime: stateless utility.
 */
public final class TypeAdmission {

  private TypeAdmission() {}

  /**
   * The first node that blocks admission, its enclosing root, and a readable reason. {@link
   * #describe()} names both the offending node and the complete type that contains it.
   */
  private record Rejection(LogicalType root, LogicalType node, String reason) {
    String describe() {
      return node.equals(root) ? reason + ": " + node : reason + " in " + root;
    }
  }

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
    Rejection rejection = firstRejected(type, false);
    return rejection == null ? null : rejection.node();
  }

  /**
   * The outermost descendant of {@code type} that storage cannot decode, or {@code null} when
   * {@code type} is storage-readable.
   */
  public static LogicalType firstNonReadable(LogicalType type) {
    Rejection rejection = firstRejected(type, true);
    return rejection == null ? null : rejection.node();
  }

  /**
   * A readable path to the first fact that blocks query admission, for example {@code "STRUCT(a
   * INT32): INT32 is not a query type"}, or {@code null} when {@code type} is query-admitted.
   */
  public static String firstRejectionPath(LogicalType type) {
    return path(firstRejected(type, false));
  }

  /** {@link #firstRejectionPath(LogicalType)} against the storage-readable rule. */
  public static String firstStorageRejectionPath(LogicalType type) {
    return path(firstRejected(type, true));
  }

  private static String path(Rejection rejection) {
    return rejection == null ? null : rejection.describe();
  }

  private static Rejection firstRejected(LogicalType type, boolean storage) {
    if (type == null) {
      throw new IllegalArgumentException("type");
    }
    int depth = depth(type);
    if (depth > Limits.MAX_NESTING_DEPTH) {
      return new Rejection(
          type,
          type,
          "nesting depth "
              + depth
              + " exceeds "
              + Limits.MAX_NESTING_DEPTH
              + " (query "
              + !storage
              + ")");
    }
    return walk(type, type, storage);
  }

  /** The nesting depth of the type tree; a scalar has depth zero. */
  private static int depth(LogicalType type) {
    return switch (type.extraTypeInfo()) {
      case LogicalType.ListTypeInfo list -> 1 + depth(list.child());
      case LogicalType.ArrayTypeInfo array -> 1 + depth(array.child());
      case LogicalType.StructTypeInfo struct -> {
        int deepest = 0;
        for (LogicalType.StructField field : struct.fields()) {
          deepest = Math.max(deepest, depth(field.type()));
        }
        yield 1 + deepest;
      }
      case LogicalType.DecimalTypeInfo decimal -> 0;
      case LogicalType.None none -> 0;
    };
  }

  private static Rejection walk(LogicalType root, LogicalType type, boolean storage) {
    return switch (type.extraTypeInfo()) {
      case LogicalType.None none ->
          admitsLeaf(type, storage)
              ? null
              : new Rejection(
                  root,
                  type,
                  type + " is not a " + (storage ? "storage-readable" : "query") + " type");
      case LogicalType.DecimalTypeInfo decimal ->
          new Rejection(root, type, "DECIMAL has no decoder");
      case LogicalType.ListTypeInfo list -> {
        if (type.id() != LogicalTypeId.LIST && type.id() != LogicalTypeId.MAP) {
          yield new Rejection(root, type, type.id().name() + " cannot carry a list child");
        }
        yield walk(root, list.child(), storage);
      }
      case LogicalType.ArrayTypeInfo array -> {
        if (type.id() != LogicalTypeId.ARRAY) {
          yield new Rejection(root, type, type.id().name() + " cannot carry an array child");
        }
        if (array.numElements() > Integer.MAX_VALUE) {
          yield new Rejection(
              root, type, "ARRAY element count " + array.numElements() + " overflows");
        }
        yield walk(root, array.child(), storage);
      }
      case LogicalType.StructTypeInfo struct -> walkStruct(root, type, struct, storage);
    };
  }

  private static Rejection walkStruct(
      LogicalType root, LogicalType type, LogicalType.StructTypeInfo struct, boolean storage) {
    return switch (type.id()) {
      case STRUCT -> {
        if (struct.fields().isEmpty()) {
          yield new Rejection(root, type, "empty STRUCT");
        }
        for (LogicalType.StructField field : struct.fields()) {
          Rejection rejection = walk(root, field.type(), storage);
          if (rejection != null) {
            yield rejection;
          }
        }
        yield null;
      }
      case UNION -> {
        // The leading native field is the UINT16 tag, not a member.
        int members = struct.fields().size() - 1;
        if (members < 1) {
          yield new Rejection(root, type, "UNION has no member");
        }
        if (members > VectorLayout.MAX_UNION_MEMBERS) {
          yield new Rejection(
              root,
              type,
              "UNION has "
                  + members
                  + " members, at most "
                  + VectorLayout.MAX_UNION_MEMBERS
                  + " are supported");
        }
        for (int i = 1; i < struct.fields().size(); i++) {
          Rejection rejection = walk(root, struct.fields().get(i).type(), storage);
          if (rejection != null) {
            yield rejection;
          }
        }
        yield null;
      }
      case NODE, REL, RECURSIVE_REL -> new Rejection(root, type, "graph value");
      // Every other ID has no struct extra information, so the type constructor cannot build it
      // with a StructTypeInfo; listing them keeps the switch exhaustive for the compiler.
      case ANY,
          SERIAL,
          BOOL,
          INT64,
          INT32,
          INT16,
          INT8,
          UINT64,
          UINT32,
          UINT16,
          UINT8,
          INT128,
          DOUBLE,
          FLOAT,
          DATE,
          TIMESTAMP,
          TIMESTAMP_SEC,
          TIMESTAMP_MS,
          TIMESTAMP_NS,
          TIMESTAMP_TZ,
          INTERVAL,
          DECIMAL,
          INTERNAL_ID,
          UINT128,
          STRING,
          BLOB,
          LIST,
          ARRAY,
          MAP,
          POINTER,
          UUID,
          JSON ->
          throw new AssertionError("unexpected struct-shaped type " + type.id());
    };
  }

  /** A leaf is admitted when its support row is {@code QUERY}, plus {@code SCAN} for storage. */
  private static boolean admitsLeaf(LogicalType type, boolean storage) {
    TypeSupport support = type.id().support();
    return support == TypeSupport.QUERY || (storage && support == TypeSupport.SCAN);
  }
}
