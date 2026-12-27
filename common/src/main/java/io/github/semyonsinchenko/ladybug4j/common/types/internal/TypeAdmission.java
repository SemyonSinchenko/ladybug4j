package io.github.semyonsinchenko.ladybug4j.common.types.internal;

import io.github.semyonsinchenko.ladybug4j.common.contract.Limits;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.TypeSupport;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import java.util.List;
import java.util.function.Function;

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
 * <p>A top-level {@code NODE} or {@code REL} is admitted only as a complete value: its exact native
 * base fields in order, then property fields that are {@code QUERY} or {@code SCAN} scalar leaves
 * or query-admitted nested types. A field-less value, a misplaced base field, and any graph type
 * below another type are rejected, with two exceptions:
 *
 * <ul>
 *   <li><b>Graph list</b>: a {@code LIST} whose element is a complete admitted {@code NODE} or
 *       {@code REL}, admitted at the top level and as a field of an admitted path.
 *   <li><b>Path</b>: a top-level {@code RECURSIVE_REL} with exactly the fields {@code _NODES} (a
 *       graph list of nodes) and {@code _RELS} (a graph list of relationships), in that order.
 * </ul>
 *
 * <p>Structural rules, checked before any allocation: a {@code STRUCT} has at least one field, a
 * {@code UNION} has one to {@link VectorLayout#MAX_UNION_MEMBERS} members, and nesting is at most
 * {@link Limits#MAX_NESTING_DEPTH} edges deep (a scalar has depth zero). A union's leading {@code
 * tag} field is metadata, not a member, and is skipped. A {@code DECIMAL(p, s)} leaf follows the
 * {@code DECIMAL} support row whatever its precision and scale. Graph types below another type and
 * every other non-leaf support class are rejected.
 *
 * <p>Key and ordering admission are separate: they are the function layer's key shapes.
 *
 * <p>Lifetime: stateless utility.
 */
public final class TypeAdmission {

  private static final List<String> NODE_BASE_FIELDS = List.of("_ID", "_LABEL");
  private static final List<LogicalTypeId> NODE_BASE_TYPES =
      List.of(LogicalTypeId.INTERNAL_ID, LogicalTypeId.STRING);

  /** Native field names of a {@code RECURSIVE_REL}: field 0 holds nodes and field 1 rels. */
  public static final String PATH_NODES_FIELD = "_NODES";

  public static final String PATH_RELS_FIELD = "_RELS";

  private static final List<String> REL_BASE_FIELDS = List.of("_SRC", "_DST", "_LABEL", "_ID");
  private static final List<LogicalTypeId> REL_BASE_TYPES =
      List.of(
          LogicalTypeId.INTERNAL_ID,
          LogicalTypeId.INTERNAL_ID,
          LogicalTypeId.STRING,
          LogicalTypeId.INTERNAL_ID);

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
    return firstRejected(type, false, LogicalTypeId::support) == null;
  }

  /** Whether native storage of {@code type} decodes into vectors. */
  public static boolean isStorageReadable(LogicalType type) {
    return firstRejected(type, true, LogicalTypeId::support) == null;
  }

  /**
   * The outermost descendant of {@code type}, {@code type} itself included, that queries cannot
   * take, or {@code null} when {@code type} is query-admitted.
   */
  public static LogicalType firstNonQuery(LogicalType type) {
    Rejection rejection = firstRejected(type, false, LogicalTypeId::support);
    return rejection == null ? null : rejection.node();
  }

  /**
   * The outermost descendant of {@code type} that storage cannot decode, or {@code null} when
   * {@code type} is storage-readable.
   */
  public static LogicalType firstNonReadable(LogicalType type) {
    Rejection rejection = firstRejected(type, true, LogicalTypeId::support);
    return rejection == null ? null : rejection.node();
  }

  /**
   * A readable path to the first fact that blocks query admission, for example {@code "STRUCT(a
   * INT32): INT32 is not a query type"}, or {@code null} when {@code type} is query-admitted.
   */
  public static String firstRejectionPath(LogicalType type) {
    return path(firstRejected(type, false, LogicalTypeId::support));
  }

  /** {@link #firstRejectionPath(LogicalType)} against the storage-readable rule. */
  public static String firstStorageRejectionPath(LogicalType type) {
    return path(firstRejected(type, true, LogicalTypeId::support));
  }

  /**
   * {@link #firstRejectionPath(LogicalType)} or, with {@code storage}, {@link
   * #firstStorageRejectionPath(LogicalType)} under a substitute support assignment. A test seam: no
   * type row is {@code SCAN}, so the scan-only rules are exercised with a synthetic assignment.
   */
  static String firstRejectionPath(
      LogicalType type, boolean storage, Function<LogicalTypeId, TypeSupport> support) {
    return path(firstRejected(type, storage, support));
  }

  /** {@link #firstNonQuery(LogicalType)} under a substitute support assignment (test seam). */
  static LogicalType firstNonQuery(LogicalType type, Function<LogicalTypeId, TypeSupport> support) {
    Rejection rejection = firstRejected(type, false, support);
    return rejection == null ? null : rejection.node();
  }

  private static String path(Rejection rejection) {
    return rejection == null ? null : rejection.describe();
  }

  private static Rejection firstRejected(
      LogicalType type, boolean storage, Function<LogicalTypeId, TypeSupport> support) {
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
    if (type.id() == LogicalTypeId.NODE || type.id() == LogicalTypeId.REL) {
      return walkGraphValue(type, support);
    }
    if (type.id() == LogicalTypeId.RECURSIVE_REL) {
      return walkPath(type, support);
    }
    if (isGraphList(type)) {
      return walkGraphList(type, type, support);
    }
    return walk(type, type, storage, support);
  }

  /** Whether {@code type} is a {@code LIST} whose element is a {@code NODE} or {@code REL}. */
  public static boolean isGraphList(LogicalType type) {
    return type.id() == LogicalTypeId.LIST
        && type.extraTypeInfo() instanceof LogicalType.ListTypeInfo list
        && (list.child().id() == LogicalTypeId.NODE || list.child().id() == LogicalTypeId.REL);
  }

  /** A graph list: its element must be a complete admitted value. */
  private static Rejection walkGraphList(
      LogicalType root, LogicalType type, Function<LogicalTypeId, TypeSupport> support) {
    LogicalType element = ((LogicalType.ListTypeInfo) type.extraTypeInfo()).child();
    Rejection rejection = walkGraphValue(element, support);
    return rejection == null
        ? null
        : new Rejection(root, rejection.node(), "list element: " + rejection.reason());
  }

  /**
   * A complete top-level path: {@code _NODES} as a graph list of nodes, then {@code _RELS} as a
   * graph list of relationships, as native {@code bind_graph_pattern.cpp} builds it.
   */
  private static Rejection walkPath(
      LogicalType type, Function<LogicalTypeId, TypeSupport> support) {
    List<LogicalType.StructField> fields =
        ((LogicalType.StructTypeInfo) type.extraTypeInfo()).fields();
    if (fields.size() != 2) {
      return new Rejection(
          type,
          type,
          "incomplete path value: expected fields "
              + PATH_NODES_FIELD
              + " and "
              + PATH_RELS_FIELD
              + ", found "
              + fields.size()
              + " fields");
    }
    String[] names = {PATH_NODES_FIELD, PATH_RELS_FIELD};
    LogicalTypeId[] elements = {LogicalTypeId.NODE, LogicalTypeId.REL};
    for (int i = 0; i < 2; i++) {
      LogicalType.StructField field = fields.get(i);
      LogicalType fieldType = field.type();
      if (!field.name().equals(names[i])
          || !isGraphList(fieldType)
          || ((LogicalType.ListTypeInfo) fieldType.extraTypeInfo()).child().id() != elements[i]) {
        return new Rejection(
            type,
            type,
            "path value field "
                + i
                + " is "
                + field.name()
                + " "
                + fieldType
                + ", expected "
                + names[i]
                + " "
                + elements[i]
                + "[]");
      }
      Rejection rejection = walkGraphList(type, fieldType, support);
      if (rejection != null) {
        return new Rejection(
            type, rejection.node(), "field " + field.name() + ": " + rejection.reason());
      }
    }
    return null;
  }

  /**
   * A complete top-level {@code NODE} or {@code REL}: its exact native base fields, then property
   * fields. Property fields may be {@code QUERY} or {@code SCAN} leaves, because a value is only
   * returned, keyed by its internal ID, or carried as a payload; a nested property field must be
   * query-admitted.
   */
  private static Rejection walkGraphValue(
      LogicalType type, Function<LogicalTypeId, TypeSupport> support) {
    LogicalType.StructTypeInfo struct = (LogicalType.StructTypeInfo) type.extraTypeInfo();
    List<LogicalType.StructField> fields = struct.fields();
    boolean node = type.id() == LogicalTypeId.NODE;
    List<String> names = node ? NODE_BASE_FIELDS : REL_BASE_FIELDS;
    List<LogicalTypeId> baseTypes = node ? NODE_BASE_TYPES : REL_BASE_TYPES;
    if (fields.size() < names.size()) {
      return new Rejection(
          type,
          type,
          "incomplete graph value: expected "
              + names.size()
              + " base fields, found "
              + fields.size());
    }
    for (int i = 0; i < names.size(); i++) {
      LogicalType.StructField field = fields.get(i);
      if (!field.name().equals(names.get(i)) || field.type().id() != baseTypes.get(i)) {
        return new Rejection(
            type,
            type,
            "graph value field "
                + i
                + " is "
                + field.name()
                + " "
                + field.type()
                + ", expected "
                + names.get(i)
                + " "
                + baseTypes.get(i));
      }
    }
    for (int i = names.size(); i < fields.size(); i++) {
      LogicalType.StructField field = fields.get(i);
      Rejection rejection = walkValueProperty(type, field.type(), support);
      if (rejection != null) {
        return new Rejection(
            rejection.root(),
            rejection.node(),
            "field " + field.name() + ": " + rejection.reason());
      }
    }
    return null;
  }

  /** A property field of a complete value: a QUERY/SCAN leaf or a query-admitted nested type. */
  private static Rejection walkValueProperty(
      LogicalType root, LogicalType type, Function<LogicalTypeId, TypeSupport> support) {
    if (type.id() == LogicalTypeId.NODE
        || type.id() == LogicalTypeId.REL
        || type.id() == LogicalTypeId.RECURSIVE_REL) {
      return new Rejection(root, type, "graph value below another type");
    }
    if (type.extraTypeInfo() != LogicalType.None.NONE) {
      return walk(root, type, false, support);
    }
    TypeSupport leaf = support.apply(type.id());
    if (leaf == TypeSupport.QUERY || leaf == TypeSupport.SCAN) {
      return null;
    }
    return new Rejection(root, type, type + " is not a value property type");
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

  private static Rejection walk(
      LogicalType root,
      LogicalType type,
      boolean storage,
      Function<LogicalTypeId, TypeSupport> support) {
    return switch (type.extraTypeInfo()) {
      case LogicalType.None none ->
          admitsLeaf(type, storage, support)
              ? null
              : new Rejection(
                  root,
                  type,
                  type + " is not a " + (storage ? "storage-readable" : "query") + " type");
      case LogicalType.DecimalTypeInfo decimal ->
          admitsLeaf(type, storage, support)
              ? null
              : new Rejection(
                  root,
                  type,
                  type + " is not a " + (storage ? "storage-readable" : "query") + " type");
      case LogicalType.ListTypeInfo list -> {
        if (type.id() != LogicalTypeId.LIST && type.id() != LogicalTypeId.MAP) {
          yield new Rejection(root, type, type.id().name() + " cannot carry a list child");
        }
        yield walk(root, list.child(), storage, support);
      }
      case LogicalType.ArrayTypeInfo array -> {
        if (type.id() != LogicalTypeId.ARRAY) {
          yield new Rejection(root, type, type.id().name() + " cannot carry an array child");
        }
        if (array.numElements() > Integer.MAX_VALUE) {
          yield new Rejection(
              root, type, "ARRAY element count " + array.numElements() + " overflows");
        }
        yield walk(root, array.child(), storage, support);
      }
      case LogicalType.StructTypeInfo struct -> walkStruct(root, type, struct, storage, support);
    };
  }

  private static Rejection walkStruct(
      LogicalType root,
      LogicalType type,
      LogicalType.StructTypeInfo struct,
      boolean storage,
      Function<LogicalTypeId, TypeSupport> support) {
    return switch (type.id()) {
      case STRUCT -> {
        if (struct.fields().isEmpty()) {
          yield new Rejection(root, type, "empty STRUCT");
        }
        for (LogicalType.StructField field : struct.fields()) {
          Rejection rejection = walk(root, field.type(), storage, support);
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
          Rejection rejection = walk(root, struct.fields().get(i).type(), storage, support);
          if (rejection != null) {
            yield rejection;
          }
        }
        yield null;
      }
      case NODE, REL, RECURSIVE_REL -> new Rejection(root, type, "graph value below another type");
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
  private static boolean admitsLeaf(
      LogicalType type, boolean storage, Function<LogicalTypeId, TypeSupport> support) {
    TypeSupport leaf = support.apply(type.id());
    return leaf == TypeSupport.QUERY || (storage && leaf == TypeSupport.SCAN);
  }
}
