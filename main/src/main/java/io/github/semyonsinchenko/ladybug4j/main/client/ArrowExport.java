package io.github.semyonsinchenko.ladybug4j.main.client;

import io.github.semyonsinchenko.ladybug4j.api.ClientErrorCodes;
import io.github.semyonsinchenko.ladybug4j.api.ClientException;
import io.github.semyonsinchenko.ladybug4j.common.compat.ser.NativeLayouts;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.memory.ArrowCData;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryLimitExceededException;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryManager;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryPool;
import io.github.semyonsinchenko.ladybug4j.common.memory.SegmentLifetimeMode;
import io.github.semyonsinchenko.ladybug4j.common.memory.accounting.MemorySizes;
import io.github.semyonsinchenko.ladybug4j.common.support.Placeholder;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.common.types.internal.TypeAdmission;
import io.github.semyonsinchenko.ladybug4j.common.vector.NestedPublication;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorView;
import io.github.semyonsinchenko.ladybug4j.common.vector.internal.NestedVectors;
import io.github.semyonsinchenko.ladybug4j.function.CastRules;
import io.github.semyonsinchenko.ladybug4j.main.Database;
import io.github.semyonsinchenko.ladybug4j.main.MainContracts;
import io.github.semyonsinchenko.ladybug4j.main.QueryResult;
import io.github.semyonsinchenko.ladybug4j.processor.QueryExecutionException;
import io.github.semyonsinchenko.ladybug4j.processor.result.ResultBatch;
import io.github.semyonsinchenko.ladybug4j.processor.result.ResultBatch.PublishedBuffer;
import io.github.semyonsinchenko.ladybug4j.processor.result.ResultHolder;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;

/**
 * The Arrow C Data Interface export mapping of compatibility level A0: the one Arrow type of each
 * exportable logical type, and whether its buffers cross as views of the result batches' own
 * buffers or as a counted copy. {@code STRING} is {@code large_utf8}, not native {@code v0.22.1}'s
 * {@code utf8}, because result strings use {@code int64} offsets; the contract's {@code
 * Types.ArrowFormat} keeps recording native's format. Every logical type that can reach a result
 * column has a mapping; {@link #requireExportable} enforces that at prepare.
 *
 * <p>Query-admitted nested columns export recursively: {@code LIST} as {@code +l} and {@code ARRAY}
 * as {@code +w:<size>}, both with one child {@code l} as native {@code ArrowConverter}; {@code
 * STRUCT} as {@code +s} with its fields; {@code MAP} as {@code +m} over its list storage, with a
 * non-nullable {@code entries} struct of a non-nullable {@code KEY} and a nullable {@code VALUE};
 * {@code UNION} as {@code +ud:0,1,...} with its members, no tag child, and no validity buffer, each
 * row's type ID being its stored tag (native picks the first member of the value's type, so
 * same-typed members diverge) and a null union referencing a null member-zero value. A map with a
 * null key has no Arrow form: the batch holding it fails with native's {@code Cannot convert map
 * with null key to Arrow: <map>} text, the map rendered only on that failure path. Leaves inside a
 * nested value use the nested storage directly: {@code BOOL} is bit-packed {@code b} and {@code
 * STRING} is {@code utf8} ({@code int32} offsets), so a nested column crosses with no copy, except
 * the value buffer of an {@code INTERVAL} leaf, which is a counted conversion; other leaves use
 * their scalar mapping. The schema needs every child type, so it is built from complete {@link
 * LogicalType}s; a bare nested type ID has no mapping.
 *
 * <p>Native counterpart: {@code ArrowConverter} in {@code src/include/common/arrow/
 * arrow_converter.h}.
 *
 * <p>Lifetime: stateless apart from the process-wide count of live exported streams and arrays,
 * process-wide because exports may outlive their session and their database; the JVM must outlive
 * every live export. The C structs and callbacks are {@link ArrowCData}'s.
 */
public final class ArrowExport {

  /** How the buffers of an exported type reach the consumer. */
  public enum Copy {
    /** Views of the result batches' own buffers. */
    ZERO_COPY,
    /** One copy per exported batch, counted as {@code CopyReason.INTEROP}. */
    INTEROP,
    /**
     * Views for a {@code DECIMAL} of precision above 18, whose values are 16 bytes; a narrower
     * decimal's 2-, 4- or 8-byte values are sign-extended into 16-byte {@code decimal128} values,
     * one copy per exported batch, counted as {@code CopyReason.DECIMAL_WIDENING}.
     */
    DECIMAL_WIDENING,
    /**
     * {@code INTERVAL} values converted from microseconds to {@code month_day_nano} nanoseconds in
     * an export-owned buffer, one copy per exported batch, counted as {@code
     * CopyReason.INTERVAL_NANOS}; the validity stays the batch's own.
     */
    INTERVAL_NANOS,
    /**
     * {@code UUID} values converted from the stored little-endian {@code INT128}, top bit flipped,
     * to the 16 big-endian bytes of {@code arrow.uuid} in an export-owned buffer, one copy per
     * exported batch, counted as {@code CopyReason.UUID_BYTES}.
     */
    UUID_BYTES
  }

  /**
   * The export of one logical type: its C Data format string and copy class. The bare {@code
   * DECIMAL} mapping has the placeholder format {@code d:p,s}, because the format needs the
   * precision and scale; {@link #mapping(LogicalType)} gives a decimal's own.
   */
  public record Mapping(String format, Copy copy) {}

  /** The largest precision whose decimal values are narrower than 16 bytes. */
  private static final int WIDENED_PRECISION = 18;

  /**
   * The live exported streams, from their export until their release, and arrays, from their {@code
   * get_next} until their last release. Carries a count only, no ownership.
   */
  private static final AtomicLong LIVE_EXPORTS = new AtomicLong();

  private ArrowExport() {}

  /** The export mapping of {@code type}, or {@code null} when the type is not exportable. */
  public static Mapping mapping(LogicalTypeId type) {
    return switch (type) {
      // Native ArrowConverter exports SERIAL as int64: it is a stored INT64 column.
      case INT64, SERIAL -> new Mapping("l", Copy.ZERO_COPY);
      case INT32 -> new Mapping("i", Copy.ZERO_COPY);
      case INT16 -> new Mapping("s", Copy.ZERO_COPY);
      case INT8 -> new Mapping("c", Copy.ZERO_COPY);
      case UINT64 -> new Mapping("L", Copy.ZERO_COPY);
      case UINT32 -> new Mapping("I", Copy.ZERO_COPY);
      case UINT16 -> new Mapping("S", Copy.ZERO_COPY);
      case UINT8 -> new Mapping("C", Copy.ZERO_COPY);
      // Native ArrowConverter exports INT128 as decimal128(38, 0): the same 16 bytes.
      case INT128 -> new Mapping("d:38,0", Copy.ZERO_COPY);
      case DECIMAL -> new Mapping("d:p,s", Copy.DECIMAL_WIDENING);
      case DOUBLE -> new Mapping("g", Copy.ZERO_COPY);
      case FLOAT -> new Mapping("f", Copy.ZERO_COPY);
      case DATE -> new Mapping("tdD", Copy.ZERO_COPY);
      // Native ArrowConverter exports each timestamp type's raw INT64 count in its own unit.
      case TIMESTAMP -> new Mapping("tsu:", Copy.ZERO_COPY);
      case TIMESTAMP_SEC -> new Mapping("tss:", Copy.ZERO_COPY);
      case TIMESTAMP_MS -> new Mapping("tsm:", Copy.ZERO_COPY);
      case TIMESTAMP_NS -> new Mapping("tsn:", Copy.ZERO_COPY);
      case TIMESTAMP_TZ -> new Mapping("tsu:UTC", Copy.ZERO_COPY);
      // Native's tDu cannot hold months and days; the contract keeps it as the record of native.
      case INTERVAL -> new Mapping("tin", Copy.INTERVAL_NANOS);
      case BOOL -> new Mapping("b", Copy.INTEROP);
      case STRING -> new Mapping("U", Copy.ZERO_COPY);
      // Native exports BLOB as binary over the string buffers, and refuses JSON,
      // whose values are UTF-8 text by construction, exported here as a string beyond native.
      case BLOB -> new Mapping("Z", Copy.ZERO_COPY);
      case JSON -> new Mapping("U", Copy.ZERO_COPY);
      // Native exports UUID as fixed-size binary 16 with the arrow.uuid extension, big-endian.
      case UUID -> new Mapping("w:16", Copy.UUID_BYTES);
      case INTERNAL_ID -> new Mapping("+s", Copy.ZERO_COPY);
      case ANY,
          NODE,
          REL,
          RECURSIVE_REL,
          // Native ArrowConverter has no UINT128 export either.
          UINT128,
          LIST,
          ARRAY,
          STRUCT,
          MAP,
          UNION,
          POINTER ->
          null;
    };
  }

  /**
   * The export mapping of the scalar {@code type}, a decimal's with its own precision and scale, or
   * {@code null} when the type is not exportable as a scalar column.
   */
  public static Mapping mapping(LogicalType type) {
    if (type.extraTypeInfo() instanceof LogicalType.DecimalTypeInfo decimal) {
      // Native ArrowConverter exports every decimal as decimal128(p, s), the format's default.
      return new Mapping(
          "d:" + decimal.precision() + "," + decimal.scale(),
          decimal.precision() > WIDENED_PRECISION ? Copy.ZERO_COPY : Copy.DECIMAL_WIDENING);
    }
    return mapping(type.id());
  }

  /**
   * Checks that every column of {@code names} and the complete {@code types} has an export mapping:
   * a scalar mapping, or a query-admitted nested type - {@code LIST} ({@code +l}), {@code ARRAY}
   * ({@code +w:<size>}), {@code STRUCT} ({@code +s}), {@code MAP} ({@code +m}) or {@code UNION}
   * ({@code +ud:i,...}) - whose descendants all have mappings, or a query-admitted top-level {@code
   * NODE} or {@code REL} value ({@code +s} of its fields). A {@code DECIMAL} or {@code UINT128}
   * descendant has no mapping: nested values cross without a copy, and a nested decimal would need
   * its widening.
   *
   * @throws io.github.semyonsinchenko.ladybug4j.common.support.UnsupportedFeatureException {@code
   *     LBJ-main-arrow-export-type} naming the first column without one
   */
  public static void requireExportable(List<String> names, List<LogicalType> types) {
    for (int c = 0; c < names.size(); c++) {
      LogicalType type = types.get(c);
      boolean nested = isNested(type);
      boolean exportable = nested ? TypeAdmission.isQueryAdmitted(type) : mapping(type) != null;
      if (nested && exportable) {
        // Throws for a descendant without a mapping.
        field(names.get(c), names.get(c), type, false);
      }
      if (!exportable) {
        throw Placeholder.fail(
            MainContracts.ARROW_EXPORT_TYPE,
            "column '"
                + names.get(c)
                + "' has logical type "
                + types.get(c)
                + ", which has no export");
      }
    }
  }

  /**
   * The schema of columns {@code names} of the complete logical types {@code types}, in order.
   * Every field is nullable; an {@code INTERNAL_ID} field, also inside a nested value, is a struct
   * of the non-nullable {@code int64} children {@code offset} and {@code table}. A nested type's
   * shape is checked as its execution layout is, so an invalid shape fails here, before any batch
   * is taken or retained.
   *
   * @throws io.github.semyonsinchenko.ladybug4j.common.support.UnsupportedFeatureException {@code
   *     LBJ-main-arrow-export-type} naming the first column with a type, or a descendant type,
   *     without a mapping
   * @throws IllegalArgumentException for an invalid nested shape, such as a union of no members
   */
  static ArrowCData.Schema schema(List<String> names, List<LogicalType> types) {
    List<ArrowCData.Schema> fields = new ArrayList<>(names.size());
    for (int c = 0; c < names.size(); c++) {
      LogicalType type = types.get(c);
      if ((type.id() == LogicalTypeId.NODE
              || type.id() == LogicalTypeId.REL
              || type.id() == LogicalTypeId.RECURSIVE_REL
              || TypeAdmission.isGraphList(type))
          && !TypeAdmission.isQueryAdmitted(type)) {
        // An incomplete graph value, graph list or path has no export, before any layout check.
        throw unmapped(names.get(c), type);
      }
      if (isNested(type)) {
        NestedVectors.layoutOf(type);
      }
      fields.add(field(names.get(c), names.get(c), type, false));
    }
    return new ArrowCData.Schema("+s", "", Map.of(), false, fields);
  }

  private static boolean isNested(LogicalType type) {
    return switch (type.extraTypeInfo()) {
      case LogicalType.ListTypeInfo list -> true;
      case LogicalType.ArrayTypeInfo array -> true;
      case LogicalType.StructTypeInfo struct ->
          type.id() == LogicalTypeId.STRUCT
              || type.id() == LogicalTypeId.UNION
              || type.id() == LogicalTypeId.NODE
              || type.id() == LogicalTypeId.REL
              || type.id() == LogicalTypeId.RECURSIVE_REL;
      case LogicalType.DecimalTypeInfo decimal -> false;
      case LogicalType.None none -> false;
    };
  }

  /**
   * The field metadata key that marks a node or relationship value, with value {@code node} or
   * {@code rel}, on a top-level value field and on the element field of a graph list; and a
   * top-level path value, with value {@code path}. Native exports these values as plain structs
   * without metadata; the entry is additive and is the only way an Arrow consumer can tell a value
   * from a struct.
   */
  public static final String GRAPH_VALUE_METADATA = "ladybug4j.graph_value";

  /**
   * The field {@code name} of {@code type} in column {@code column}; {@code inside} for a
   * descendant of a nested column, whose leaves use the nested storage formats.
   */
  private static ArrowCData.Schema field(
      String column, String name, LogicalType type, boolean inside) {
    return switch (type.extraTypeInfo()) {
      case LogicalType.ListTypeInfo list ->
          type.id() == LogicalTypeId.MAP
              ? mapField(column, name, list.child())
              : ArrowCData.Schema.of("+l", name, listElement(column, type, list.child(), inside));
      case LogicalType.ArrayTypeInfo array ->
          ArrowCData.Schema.of(
              "+w:" + array.numElements(), name, field(column, "l", array.child(), true));
      case LogicalType.StructTypeInfo struct -> {
        if (type.id() == LogicalTypeId.RECURSIVE_REL) {
          if (inside || struct.fields().isEmpty()) {
            throw unmapped(column, type);
          }
          List<ArrowCData.Schema> lists = new ArrayList<>(2);
          for (LogicalType.StructField list : struct.fields()) {
            lists.add(field(column, list.name(), list.type(), false));
          }
          yield new ArrowCData.Schema(
              "+s", name, Map.of(GRAPH_VALUE_METADATA, "path"), true, lists);
        }
        boolean graph = type.id() == LogicalTypeId.NODE || type.id() == LogicalTypeId.REL;
        if (graph && (inside || struct.fields().isEmpty())) {
          throw unmapped(column, type);
        }
        if (!graph && type.id() != LogicalTypeId.STRUCT && type.id() != LogicalTypeId.UNION) {
          throw unmapped(column, type);
        }
        // A native union's first field is its tag, which the dense union carries as type IDs.
        int first = type.id() == LogicalTypeId.UNION ? 1 : 0;
        List<ArrowCData.Schema> children = new ArrayList<>(struct.fields().size());
        for (int i = first; i < struct.fields().size(); i++) {
          LogicalType.StructField member = struct.fields().get(i);
          children.add(field(column, member.name(), member.type(), true));
        }
        if (graph) {
          Map<String, String> metadata =
              Map.of(GRAPH_VALUE_METADATA, type.id() == LogicalTypeId.NODE ? "node" : "rel");
          yield new ArrowCData.Schema("+s", name, metadata, true, children);
        }
        if (type.id() == LogicalTypeId.STRUCT) {
          yield new ArrowCData.Schema("+s", name, Map.of(), true, children);
        }
        StringBuilder format = new StringBuilder("+ud:");
        for (int i = 0; i < children.size(); i++) {
          format.append(i == 0 ? "" : ",").append(i);
        }
        yield new ArrowCData.Schema(format.toString(), name, Map.of(), true, children);
      }
      case LogicalType.DecimalTypeInfo decimal -> {
        if (inside) {
          throw unmapped(column, type);
        }
        yield ArrowCData.Schema.of(mapping(type).format(), name);
      }
      case LogicalType.None none -> leaf(column, name, type.id(), inside);
    };
  }

  /**
   * The element field {@code l} of a list: a graph list's node or relationship value at the top
   * level or as a path's field, which call it with {@code inside} unset; any other element as a
   * nested descendant. A graph list below another type has no export.
   */
  private static ArrowCData.Schema listElement(
      String column, LogicalType list, LogicalType element, boolean inside) {
    if (!TypeAdmission.isGraphList(list)) {
      return field(column, "l", element, true);
    }
    if (inside) {
      throw unmapped(column, list);
    }
    return graphValueField(column, "l", element);
  }

  /**
   * A node or relationship value field: {@code +s} of its fields in type order, marked with {@link
   * #GRAPH_VALUE_METADATA}; the element of a graph list and the top-level value use it alike.
   */
  private static ArrowCData.Schema graphValueField(String column, String name, LogicalType value) {
    List<LogicalType.StructField> fields = CastRules.fields(value);
    if (fields.isEmpty()) {
      throw unmapped(column, value);
    }
    List<ArrowCData.Schema> children = new ArrayList<>(fields.size());
    for (LogicalType.StructField field : fields) {
      children.add(field(column, field.name(), field.type(), true));
    }
    Map<String, String> metadata =
        Map.of(GRAPH_VALUE_METADATA, value.id() == LogicalTypeId.NODE ? "node" : "rel");
    return new ArrowCData.Schema("+s", name, metadata, true, children);
  }

  /**
   * Native {@code ArrowConverter}'s map: {@code +m} of a non-nullable {@code entries} struct of a
   * non-nullable {@code KEY} and a nullable {@code VALUE}, over the map's list storage.
   */
  private static ArrowCData.Schema mapField(String column, String name, LogicalType entry) {
    List<LogicalType.StructField> fields = CastRules.fields(entry);
    ArrowCData.Schema key = field(column, fields.get(0).name(), fields.get(0).type(), true);
    ArrowCData.Schema value = field(column, fields.get(1).name(), fields.get(1).type(), true);
    ArrowCData.Schema entries =
        new ArrowCData.Schema("+s", "entries", Map.of(), false, List.of(key.notNullable(), value));
    return ArrowCData.Schema.of("+m", name, entries);
  }

  private static ArrowCData.Schema leaf(
      String column, String name, LogicalTypeId type, boolean inside) {
    Mapping mapping = mapping(type);
    if (mapping == null || type == LogicalTypeId.DECIMAL) {
      throw unmapped(column, LogicalType.of(type));
    }
    if (type == LogicalTypeId.INTERNAL_ID) {
      return ArrowCData.Schema.of(mapping.format(), name, idChild("offset"), idChild("table"));
    }
    // Nested strings carry 32-bit offsets.
    String format =
        !inside
            ? mapping.format()
            : type == LogicalTypeId.STRING || type == LogicalTypeId.JSON
                ? "u"
                : type == LogicalTypeId.BLOB ? "z" : mapping.format();
    if (type == LogicalTypeId.UUID) {
      return new ArrowCData.Schema(format, name, UUID_METADATA, true, List.of());
    }
    return ArrowCData.Schema.of(format, name);
  }

  /** The canonical {@code arrow.uuid} extension of a {@code UUID} field, as native writes it. */
  private static final Map<String, String> UUID_METADATA =
      Map.of("ARROW:extension:name", "arrow.uuid", "ARROW:extension:metadata", "");

  private static RuntimeException unmapped(String column, LogicalType type) {
    return Placeholder.fail(
        MainContracts.ARROW_EXPORT_TYPE,
        "column '" + column + "' has logical type " + type + ", which has no export");
  }

  private static ArrowCData.Schema idChild(String name) {
    return ArrowCData.Schema.of("l", name).notNullable();
  }

  /**
   * Exports {@code result} into the consumer-allocated {@code ArrowArrayStream} at {@code
   * arrowArrayStreamAddress}, with the schema, values, copies, accounting, and release rules of a
   * client-session export: each {@code get_next} takes the next batch from the running query, and
   * the result's bytes return to {@code CLIENT_RESULTS} when the stream and its last array are
   * released, on whichever thread. On success the stream owns {@code result}; the caller must not
   * read or close it. {@code database} must be the database that produced {@code result}.
   *
   * @throws IllegalStateException if {@code result} is closed, was exported, or handed out a batch;
   *     the address is untouched
   * @throws IllegalArgumentException for address zero
   * @throws io.github.semyonsinchenko.ladybug4j.common.support.UnsupportedFeatureException {@code
   *     LBJ-main-arrow-export-type} for a column without an export mapping. On every failure {@code
   *     result} stays with the caller as it was
   */
  public static void exportStream(
      QueryResult result, Database database, long arrowArrayStreamAddress) {
    if (arrowArrayStreamAddress == 0) {
      throw new IllegalArgumentException("the ArrowArrayStream address is zero");
    }
    exportStream(result, database, ArrowCData.streamStruct(arrowArrayStreamAddress));
  }

  /**
   * As {@link #exportStream(QueryResult, Database, long)}, into the consumer-allocated stream
   * struct {@code stream}, a segment of at least {@link ArrowCData#STREAM_BYTES} bytes.
   */
  public static void exportStream(QueryResult result, Database database, MemorySegment stream) {
    if (stream.byteSize() < ArrowCData.STREAM_BYTES) {
      throw new IllegalArgumentException(
          "an ArrowArrayStream needs " + ArrowCData.STREAM_BYTES + " bytes");
    }
    result.claimExport();
    ResultStream producer;
    try {
      producer = resultStream(result, database.memory());
    } catch (Throwable failure) {
      result.unclaimExport();
      throw failure;
    }
    try {
      ArrowCData.exportStream(producer, stream);
    } catch (Throwable failure) {
      abandon(producer);
      result.unclaimExport();
      throw failure;
    }
    result.markLiveExport();
    producer.export().commit();
  }

  /** Closes an export the consumer never received; its source stays with the caller. */
  static void abandon(ResultStream producer) {
    producer.export().abandon(false);
  }

  /**
   * The stream over {@code result}'s live batches: each {@code get_next} takes the next batch from
   * the running query and exports it as one array of views of that batch's own buffers, except one
   * export-owned packed bitmap per {@code BOOL} column, counted as an interop copy as the batch is
   * handed out, and one all-valid bitmap per export shared by every internal-ID child. The export
   * takes one token of the result's holder. The result stays with the caller until {@link
   * ExportedResult#commit}; any failure before that leaves it as it was.
   *
   * @throws io.github.semyonsinchenko.ladybug4j.common.support.UnsupportedFeatureException {@code
   *     LBJ-main-arrow-export-type} before anything is allocated
   */
  static ResultStream resultStream(QueryResult result, MemoryManager memory) {
    List<String> names = new ArrayList<>(result.columnCount());
    List<LogicalType> types = new ArrayList<>(result.columnCount());
    for (int c = 0; c < result.columnCount(); c++) {
      names.add(result.columnName(c));
      types.add(result.columnLogicalType(c));
    }
    return resultStream(names, types, result::next, result::detach, result.holder(), memory);
  }

  /**
   * The stream of the batches {@code next} yields until it returns {@code null}, as {@link
   * #resultStream(QueryResult, MemoryManager)} describes; {@code release} lets go of the source
   * when the stream is released, and {@code holder} reserves the batches' and the export's bytes.
   */
  static ResultStream resultStream(
      List<String> names,
      List<LogicalType> types,
      Supplier<ResultBatch> next,
      Runnable release,
      ResultHolder holder,
      MemoryManager memory) {
    ArrowCData.Schema schema = schema(names, types);
    holder.acquire();
    ExportedResult export =
        new ExportedResult(memory, new LiveSource(next, release, types), holder);
    return new ResultStream(schema, export);
  }

  /** The batches of a running query, converted to exported columns one batch at a time. */
  private static final class LiveSource implements BatchSource {

    private final Supplier<ResultBatch> next;
    private final Runnable release;
    private final List<LogicalType> types;
    // Per column, the schema-preorder paths of its map key nodes; empty for a column without maps.
    private final List<List<int[]>> mapKeyPaths;
    // Per column, the same form of path for its INTERVAL leaves; empty for a scalar column.
    private final List<List<int[]>> intervalPaths;
    // Per column, the same form of path for its UUID leaves.
    private final List<List<int[]>> uuidPaths;
    // Whether any column has an INTERVAL or UUID leaf to convert.
    private final boolean hasIntervalLeaves;

    LiveSource(Supplier<ResultBatch> next, Runnable release, List<LogicalType> types) {
      this.next = next;
      this.release = release;
      this.types = List.copyOf(types);
      List<List<int[]>> paths = new ArrayList<>(types.size());
      List<List<int[]>> intervals = new ArrayList<>(types.size());
      List<List<int[]>> uuids = new ArrayList<>(types.size());
      boolean anyInterval = false;
      for (LogicalType type : this.types) {
        List<int[]> column = new ArrayList<>();
        List<int[]> leaves = new ArrayList<>();
        List<int[]> uuidLeaves = new ArrayList<>();
        collectLeafPaths(type, new ArrayList<>(), new int[] {0}, column, leaves, uuidLeaves);
        paths.add(List.copyOf(column));
        List<int[]> nestedLeaves = isNested(type) ? List.copyOf(leaves) : List.of();
        List<int[]> nestedUuids = isNested(type) ? List.copyOf(uuidLeaves) : List.of();
        intervals.add(nestedLeaves);
        uuids.add(nestedUuids);
        anyInterval |= !nestedLeaves.isEmpty() || !nestedUuids.isEmpty();
      }
      this.mapKeyPaths = List.copyOf(paths);
      this.intervalPaths = List.copyOf(intervals);
      this.uuidPaths = List.copyOf(uuids);
      this.hasIntervalLeaves = anyInterval;
    }

    @Override
    public ResultStream.Table next(ExportedResult.Batch into) {
      ResultBatch batch = next.get();
      if (batch == null) {
        return null;
      }
      ResultBatch.Published published;
      String nullKeyMap;
      try {
        published = batch.publish();
        into.addRetains(published.retains());
        nullKeyMap = nullKeyMap(batch, published);
        if (nullKeyMap == null && hasIntervalLeaves) {
          // The leaves are read through the batch's views, so they convert before it closes.
          published = withConvertedIntervalLeaves(batch, published, into);
        }
      } catch (MemoryLimitExceededException denied) {
        throw managed(denied);
      } finally {
        // The retains keep the bytes; the batch's own buffers and token go now.
        batch.close();
      }
      if (nullKeyMap != null) {
        // The failed batch's retains roll back with it; earlier batches stay valid.
        throw new ClientException(
            ClientErrorCodes.ARROW_CONVERSION,
            "Cannot convert map with null key to Arrow: " + nullKeyMap);
      }
      try {
        return table(published, types, into);
      } catch (RuntimeException failure) {
        throw managed(failure);
      }
    }

    /**
     * {@code published} with the value buffer of every INTERVAL leaf replaced by an export-owned
     * {@code month_day_nano} conversion; every other buffer keeps its identity. All slots convert
     * without a per-row check of visibility: only when some slot is out of range does a top-down
     * walk decide whether a consumer can reach one.
     */
    private ResultBatch.Published withConvertedIntervalLeaves(
        ResultBatch batch, ResultBatch.Published published, ExportedResult.Batch into) {
      List<ResultBatch.PublishedColumn> columns = new ArrayList<>(published.columns());
      for (int c = 0; c < columns.size(); c++) {
        List<int[]> leaves = intervalPaths.get(c);
        List<int[]> uuidLeaves = uuidPaths.get(c);
        if (leaves.isEmpty() && uuidLeaves.isEmpty()) {
          continue;
        }
        VectorView root = batch.nestedView(c);
        List<NestedPublication.Node> nodes = new ArrayList<>(columns.get(c).nodes());
        for (int[] path : leaves) {
          nodes.set(path[0], convertedLeaf(root, path, nodes.get(path[0]), into));
        }
        for (int[] path : uuidLeaves) {
          nodes.set(path[0], convertedUuidLeaf(root, path, nodes.get(path[0]), into));
        }
        columns.set(
            c,
            new ResultBatch.PublishedColumn(
                ResultBatch.ColumnForm.NESTED, 0, 0, null, null, null, null, List.copyOf(nodes)));
      }
      return new ResultBatch.Published(published.rows(), List.copyOf(columns));
    }

    /**
     * A nested {@code UUID} leaf's values as {@code arrow.uuid} bytes in an export-owned buffer.
     */
    private static NestedPublication.Node convertedUuidLeaf(
        VectorView root, int[] path, NestedPublication.Node node, ExportedResult.Batch into) {
      VectorView leaf = root;
      for (int i = 1; i < path.length; i++) {
        leaf = leaf.child(path[i]);
      }
      long bytes = MemorySizes.checkedMultiply(node.length(), UUID_BYTES);
      PublishedBuffer converted = into.allocate(Math.max(1, bytes));
      convertUuids(leaf.data(), (long) leaf.base() << 4, converted.segment(), node.length());
      into.addUuidCopy(bytes);
      return new NestedPublication.Node(
          node.layout(),
          node.length(),
          node.nullCount(),
          List.of(
              node.buffers().get(0),
              new NestedPublication.Buffer(converted.retain(), converted.offset(), bytes)));
    }

    private static NestedPublication.Node convertedLeaf(
        VectorView root, int[] path, NestedPublication.Node node, ExportedResult.Batch into) {
      VectorView leaf = root;
      for (int i = 1; i < path.length; i++) {
        leaf = leaf.child(path[i]);
      }
      long bytes = MemorySizes.checkedMultiply(node.length(), INTERVAL_BYTES);
      PublishedBuffer nanos = into.allocate(Math.max(1, bytes));
      long sourceOffset = (long) leaf.base() << 4;
      if (convertIntervals(leaf.data(), sourceOffset, nanos.segment(), node.length())
          && anyReachableOutOfRange(root, path, 1, 0, root.count())) {
        throw intervalRange();
      }
      into.addIntervalNanosCopy(bytes);
      return new NestedPublication.Node(
          node.layout(),
          node.length(),
          node.nullCount(),
          List.of(
              node.buffers().get(0),
              new NestedPublication.Buffer(nanos.retain(), nanos.offset(), bytes)));
    }

    /**
     * The native text of the first map with a null key in a map-typed descendant of {@code batch},
     * or {@code null}: a published key node's null count, counted word at a time at publication, is
     * the per-batch check, and only a failing batch reads and renders values.
     */
    private String nullKeyMap(ResultBatch batch, ResultBatch.Published published) {
      for (int c = 0; c < mapKeyPaths.size(); c++) {
        List<int[]> paths = mapKeyPaths.get(c);
        if (paths.isEmpty()) {
          continue;
        }
        List<NestedPublication.Node> nodes = published.columns().get(c).nodes();
        for (int[] path : paths) {
          if (nodes.get(path[0]).nullCount() > 0) {
            return renderNullKeyMap(batch.nestedView(c), types.get(c), path);
          }
        }
      }
      return null;
    }

    /**
     * The first map holding a null key at the map node {@code path} leads to: {@code path[0]} is
     * the key node's preorder index and the rest the child indices from the column root to the map.
     */
    private static String renderNullKeyMap(VectorView root, LogicalType type, int[] path) {
      VectorView map = root;
      LogicalType mapType = type;
      for (int i = 1; i < path.length; i++) {
        map = map.child(path[i]);
        mapType = childType(mapType, path[i]);
      }
      VectorView keys = map.child(0).child(0);
      for (int row = 0; row < map.count(); row++) {
        if (!map.isValid(row)) {
          continue;
        }
        for (int e = map.listStart(row); e < map.listEnd(row); e++) {
          if (!keys.isValid(e)) {
            return NativeValueText.render(map, row, mapType);
          }
        }
      }
      throw new IllegalStateException("a published null map key has no owning map row");
    }

    @Override
    public void release() {
      release.run();
    }
  }

  /**
   * Collects the map key nodes and the INTERVAL leaves of {@code type}, a node at schema preorder
   * index {@code next[0]} reached by the child indices {@code path}. A map key is its key node's
   * preorder index followed by the child path to its map; an INTERVAL leaf is its preorder index
   * followed by the child path to the leaf. Preorder follows the published nodes: a list or array,
   * its element; a map, its entries struct, then key and value; a struct, its fields; a union, its
   * members.
   */
  private static void collectLeafPaths(
      LogicalType type,
      List<Integer> path,
      int[] next,
      List<int[]> mapKeys,
      List<int[]> intervals,
      List<int[]> uuids) {
    int index = next[0]++;
    switch (type.extraTypeInfo()) {
      case LogicalType.ListTypeInfo list -> {
        if (type.id() == LogicalTypeId.MAP) {
          // The entries struct, then the key node.
          int key = next[0] + 1;
          int[] keyPath = new int[path.size() + 1];
          keyPath[0] = key;
          for (int i = 0; i < path.size(); i++) {
            keyPath[i + 1] = path.get(i);
          }
          mapKeys.add(keyPath);
        }
        path.add(0);
        collectLeafPaths(list.child(), path, next, mapKeys, intervals, uuids);
        path.removeLast();
      }
      case LogicalType.ArrayTypeInfo array -> {
        path.add(0);
        collectLeafPaths(array.child(), path, next, mapKeys, intervals, uuids);
        path.removeLast();
      }
      case LogicalType.StructTypeInfo struct -> {
        int first = type.id() == LogicalTypeId.UNION ? 1 : 0;
        for (int i = first; i < struct.fields().size(); i++) {
          path.add(i - first);
          collectLeafPaths(struct.fields().get(i).type(), path, next, mapKeys, intervals, uuids);
          path.removeLast();
        }
      }
      case LogicalType.DecimalTypeInfo decimal -> {}
      case LogicalType.None none -> {
        // An internal-ID leaf publishes one node; its exported children are synthesized.
        if (type.id() == LogicalTypeId.INTERVAL || type.id() == LogicalTypeId.UUID) {
          int[] leafPath = new int[path.size() + 1];
          leafPath[0] = index;
          for (int i = 0; i < path.size(); i++) {
            leafPath[i + 1] = path.get(i);
          }
          (type.id() == LogicalTypeId.UUID ? uuids : intervals).add(leafPath);
        }
      }
    }
  }

  /** The complete type of execution child {@code child} of a nested {@code type}. */
  private static LogicalType childType(LogicalType type, int child) {
    return switch (type.extraTypeInfo()) {
      case LogicalType.ListTypeInfo list -> list.child();
      case LogicalType.ArrayTypeInfo array -> array.child();
      case LogicalType.StructTypeInfo struct ->
          struct.fields().get(type.id() == LogicalTypeId.UNION ? child + 1 : child).type();
      case LogicalType.DecimalTypeInfo decimal ->
          throw new IllegalArgumentException(type + " has no children");
      case LogicalType.None none -> throw new IllegalArgumentException(type + " has no children");
    };
  }

  private static ResultStream.Table table(
      ResultBatch.Published published, List<LogicalType> types, ExportedResult.Batch into) {
    long rows = published.rows();
    List<ResultStream.Column> columns = new ArrayList<>(published.columns().size());
    for (int c = 0; c < published.columns().size(); c++) {
      ResultBatch.PublishedColumn column = published.columns().get(c);
      ResultStream.Column exported =
          switch (column.form()) {
            case FIXED ->
                types.get(c).id() == LogicalTypeId.INTERVAL
                    ? intervalNanos(column, rows, into)
                    : types.get(c).id() == LogicalTypeId.UUID
                        ? uuidBytes(column, rows, into)
                        : column.width() < DECIMAL_BYTES
                                && types.get(c).id() == LogicalTypeId.DECIMAL
                            ? widenedDecimals(column, rows, into)
                            : new ResultStream.Column(
                                fixedLayout(column.width(), types.get(c).id()),
                                column.validity(),
                                column.values(),
                                null,
                                null,
                                null,
                                0);
            case BOOLEAN -> {
              PublishedBuffer bits = into.allocate(bitmapBytes(rows));
              packBits(column.values().segment(), bits.segment(), rows);
              into.recordInteropCopy((rows + 7) >>> 3);
              yield new ResultStream.Column(
                  ResultStream.Layout.BITS, column.validity(), bits, null, null, null, 0);
            }
            case STRING ->
                new ResultStream.Column(
                    ResultStream.Layout.LARGE_UTF8,
                    column.validity(),
                    column.bytes(),
                    column.offsets(),
                    null,
                    null,
                    column.stringBytes());
            case INTERNAL_ID ->
                // Published internal IDs hold table IDs in values and node offsets in offsets.
                new ResultStream.Column(
                    ResultStream.Layout.ID_STRUCT,
                    column.validity(),
                    column.offsets(),
                    null,
                    column.values(),
                    into.childValidity(rows),
                    0);
            case NESTED -> nested(column.nodes(), into);
          };
      columns.add(exported);
    }
    into.recordIntervalNanosCopy();
    return new ResultStream.Table(rows, columns);
  }

  private static final int DECIMAL_BYTES = 16;

  private static final int INTERVAL_BYTES = 16;

  /** The largest magnitude of {@code micros} whose nanoseconds fit a signed 64-bit value. */
  private static final long INTERVAL_MICROS_LIMIT = Long.MAX_VALUE / 1000;

  /**
   * An {@code INTERVAL} column's values converted into an export-owned {@code month_day_nano}
   * buffer, noted for the interval copy count; the validity stays the batch's own. Null rows hold
   * arbitrary bytes, so only a valid row out of range fails the batch; the buffer then closes with
   * the failed array.
   */
  /**
   * The {@code arrow.uuid} bytes of a top-level {@code UUID} column in an export-owned buffer,
   * noted for the UUID copy count; the validity stays the batch's own.
   */
  private static ResultStream.Column uuidBytes(
      ResultBatch.PublishedColumn column, long rows, ExportedResult.Batch into) {
    long bytes = MemorySizes.checkedMultiply(rows, UUID_BYTES);
    PublishedBuffer converted = into.allocate(Math.max(1, bytes));
    convertUuids(column.values().segment(), 0, converted.segment(), rows);
    into.addUuidCopy(bytes);
    return new ResultStream.Column(
        ResultStream.Layout.FIXED_16, column.validity(), converted, null, null, null, 0);
  }

  private static final int UUID_BYTES = 16;

  private static final ValueLayout.OfLong BE_LONG =
      ValueLayout.JAVA_LONG_UNALIGNED.withOrder(java.nio.ByteOrder.BIG_ENDIAN);

  /**
   * Copies {@code count} stored UUIDs from {@code sourceOffset} of {@code from} to the start of
   * {@code to} as native's {@code arrow.uuid} bytes: the top bit unflipped, then big-endian.
   */
  private static void convertUuids(
      MemorySegment from, long sourceOffset, MemorySegment to, long count) {
    for (long i = 0; i < count; i++) {
      long at = i << 4;
      long low = from.get(NativeLayouts.LE_LONG, sourceOffset + at);
      long high = from.get(NativeLayouts.LE_LONG, sourceOffset + at + 8);
      to.set(BE_LONG, at, high ^ Long.MIN_VALUE);
      to.set(BE_LONG, at + 8, low);
    }
  }

  private static ResultStream.Column intervalNanos(
      ResultBatch.PublishedColumn column, long rows, ExportedResult.Batch into) {
    long bytes = MemorySizes.checkedMultiply(rows, INTERVAL_BYTES);
    PublishedBuffer nanos = into.allocate(Math.max(1, bytes));
    MemorySegment from = column.values().segment();
    if (convertIntervals(from, 0, nanos.segment(), rows)
        && anyValidOutOfRange(from, column.validity().segment(), rows)) {
      throw intervalRange();
    }
    into.addIntervalNanosCopy(bytes);
    return new ResultStream.Column(
        ResultStream.Layout.FIXED_16, column.validity(), nanos, null, null, null, 0);
  }

  /**
   * Copies {@code count} 16-byte values from {@code sourceOffset} of {@code from} to the start of
   * {@code to}, multiplying {@code micros} by 1000 with wrap-around, and returns whether any slot
   * was out of range. For a value in range both differences below are non-negative; out of range,
   * at least one of them is negative without overflowing.
   */
  private static boolean convertIntervals(
      MemorySegment from, long sourceOffset, MemorySegment to, long count) {
    long signs = 0;
    for (long i = 0; i < count; i++) {
      long at = i << 4;
      long micros = from.get(NativeLayouts.LE_LONG, sourceOffset + at + 8);
      to.set(NativeLayouts.LE_LONG, at, from.get(NativeLayouts.LE_LONG, sourceOffset + at));
      to.set(NativeLayouts.LE_LONG, at + 8, micros * 1000);
      signs |= (INTERVAL_MICROS_LIMIT - micros) | (INTERVAL_MICROS_LIMIT + micros);
    }
    return signs < 0;
  }

  private static boolean microsOutOfRange(long micros) {
    return micros > INTERVAL_MICROS_LIMIT || micros < -INTERVAL_MICROS_LIMIT;
  }

  /** Whether a valid row holds an out-of-range value; runs only after a slot was out of range. */
  private static boolean anyValidOutOfRange(
      MemorySegment values, MemorySegment validity, long rows) {
    for (long row = 0; row < rows; row++) {
      boolean valid = (validity.get(ValueLayout.JAVA_BYTE, row >>> 3) >> (row & 7) & 1) != 0;
      if (valid && microsOutOfRange(values.get(NativeLayouts.LE_LONG, (row << 4) + 8))) {
        return true;
      }
    }
    return false;
  }

  /**
   * Whether a consumer can reach an out-of-range value of the INTERVAL leaf at {@code path} from
   * rows {@code [from, to)} of {@code view}, the node at depth {@code depth}: a null parent hides
   * its children, a list shows only its own range, and a union only its active member's row. Runs
   * only after a slot was out of range.
   */
  private static boolean anyReachableOutOfRange(
      VectorView view, int[] path, int depth, int from, int to) {
    for (int row = from; row < to; row++) {
      if (reachesOutOfRange(view, path, depth, row)) {
        return true;
      }
    }
    return false;
  }

  private static boolean reachesOutOfRange(VectorView view, int[] path, int depth, int row) {
    if (!view.isValid(row)) {
      return false;
    }
    if (depth == path.length) {
      long at = (((long) view.base() + row) << 4) + 8;
      return microsOutOfRange(view.data().get(NativeLayouts.LE_LONG, at));
    }
    VectorView child = view.child(path[depth]);
    return switch (view.layout().form()) {
      case LIST ->
          anyReachableOutOfRange(child, path, depth + 1, view.listStart(row), view.listEnd(row));
      case FIXED_LIST -> {
        int size = view.layout().listSize();
        yield anyReachableOutOfRange(child, path, depth + 1, row * size, (row + 1) * size);
      }
      case STRUCT -> reachesOutOfRange(child, path, depth + 1, row);
      case DENSE_UNION ->
          view.typeId(row) == path[depth]
              && reachesOutOfRange(child, path, depth + 1, view.unionOffset(row));
      case FIXED_WIDTH, BOOLEAN, UTF8, INTERNAL_ID, UNSUPPORTED ->
          throw new IllegalStateException("an INTERVAL path passes through " + view.layout());
    };
  }

  private static ClientException intervalRange() {
    return new ClientException(
        MainContracts.ARROW_INTERVAL_RANGE,
        "An interval's time part is too large to export; the limit is about 292 years.");
  }

  /**
   * A narrow decimal column's values sign-extended into an export-owned buffer of 16-byte {@code
   * decimal128} values, counted as a decimal-widening copy; the validity stays the batch's own.
   * Null rows widen whatever bytes they hold, which consumers never read.
   */
  private static ResultStream.Column widenedDecimals(
      ResultBatch.PublishedColumn column, long rows, ExportedResult.Batch into) {
    long bytes = MemorySizes.checkedMultiply(rows, DECIMAL_BYTES);
    PublishedBuffer wide = into.allocate(Math.max(1, bytes));
    MemorySegment from = column.values().segment();
    MemorySegment to = wide.segment();
    switch (column.width()) {
      case Long.BYTES -> {
        for (long row = 0; row < rows; row++) {
          long value = from.get(NativeLayouts.LE_LONG, row << 3);
          to.set(NativeLayouts.LE_LONG, row << 4, value);
          to.set(NativeLayouts.LE_LONG, (row << 4) + 8, value >> 63);
        }
      }
      case Integer.BYTES -> {
        for (long row = 0; row < rows; row++) {
          long value = from.get(NativeLayouts.LE_INT, row << 2);
          to.set(NativeLayouts.LE_LONG, row << 4, value);
          to.set(NativeLayouts.LE_LONG, (row << 4) + 8, value >> 63);
        }
      }
      case Short.BYTES -> {
        for (long row = 0; row < rows; row++) {
          long value = from.get(NativeLayouts.LE_SHORT, row << 1);
          to.set(NativeLayouts.LE_LONG, row << 4, value);
          to.set(NativeLayouts.LE_LONG, (row << 4) + 8, value >> 63);
        }
      }
      default ->
          throw new IllegalStateException(
              "a DECIMAL result column has values of " + column.width() + " bytes");
    }
    into.recordDecimalWideningCopy(bytes);
    return new ResultStream.Column(
        ResultStream.Layout.FIXED_16, column.validity(), wide, null, null, null, 0);
  }

  /**
   * A nested column over its published nodes, with the export's shared all-valid child bitmap when
   * an internal-ID leaf needs it. Adds no copy: every node's buffers are the batch's own.
   */
  private static ResultStream.Column nested(
      List<NestedPublication.Node> nodes, ExportedResult.Batch into) {
    long idRows = -1;
    for (int n = 0; n < nodes.size(); n++) {
      NestedPublication.Node node = nodes.get(n);
      if (node.layout().form() == VectorLayout.Form.INTERNAL_ID) {
        idRows = Math.max(idRows, node.length());
      }
    }
    PublishedBuffer childValidity = idRows >= 0 ? into.childValidity(Math.max(1, idRows)) : null;
    return new ResultStream.Column(
        ResultStream.Layout.NESTED, null, null, null, null, childValidity, 0, nodes);
  }

  private static ResultStream.Layout fixedLayout(int width, LogicalTypeId type) {
    return switch (width) {
      case 16 -> ResultStream.Layout.FIXED_16;
      case 8 -> ResultStream.Layout.FIXED_8;
      case 4 -> ResultStream.Layout.FIXED_4;
      case 2 -> ResultStream.Layout.FIXED_2;
      case 1 -> ResultStream.Layout.FIXED_1;
      default ->
          throw new IllegalStateException(
              "a " + type + " result column has values of " + width + " bytes");
    };
  }

  /**
   * A new {@code CLIENT_RESULTS} holder {@code name} with the database's per-query limit, for an
   * export of a session table, whose buffers are slices of one result-stream region; the caller
   * holds its first token.
   */
  static ResultHolder openHolder(MemoryManager memory, String name) {
    MemoryGovernor governor;
    try {
      governor =
          MemoryGovernor.child(
              memory,
              MemoryPool.CLIENT_RESULTS,
              name,
              memory.queryLimitBytes(),
              0,
              new MemoryMetrics(),
              SegmentLifetimeMode.RESULT_STREAM_REGION,
              null);
    } catch (RuntimeException failure) {
      throw managed(failure);
    }
    return ResultHolder.create(governor, name);
  }

  /** A denied export reservation as the managed memory error; anything else unchanged. */
  static RuntimeException managed(Throwable failure) {
    if (failure instanceof MemoryLimitExceededException) {
      return QueryExecutionException.failed(failure, QueryExecutionException.NO_OPERATOR, -1);
    }
    if (failure instanceof RuntimeException runtime) {
      return runtime;
    }
    throw (Error) failure;
  }

  /** The bytes of a bitmap of {@code rows} bits, padded to whole words for popcounts. */
  static long bitmapBytes(long rows) {
    return MemorySizes.checkedMultiply(MemorySizes.checkedAdd(rows, 63) >>> 6, Long.BYTES);
  }

  /**
   * Packs the one-byte Booleans {@code [0, rows)} of {@code bytes} into the zeroed {@code bits},
   * eight values per multiply; bits past {@code rows} stay zero.
   */
  static void packBits(MemorySegment bytes, MemorySegment bits, long rows) {
    long whole = rows >>> 3;
    for (long i = 0; i < whole; i++) {
      long eight = bytes.get(NativeLayouts.LE_LONG, i << 3) & 0x0101_0101_0101_0101L;
      // Byte k holds 0 or 1 at bit 8k; the product gathers bit 8k into bit 56 + k.
      bits.set(ValueLayout.JAVA_BYTE, i, (byte) ((eight * 0x0102_0408_1020_4080L) >>> 56));
    }
    int last = 0;
    for (long row = whole << 3; row < rows; row++) {
      last |= (bytes.get(ValueLayout.JAVA_BYTE, row) & 1) << (row & 7);
    }
    if ((rows & 7) != 0) {
      bits.set(ValueLayout.JAVA_BYTE, whole, (byte) last);
    }
  }

  /** Sets bits {@code [0, rows)} of the zeroed {@code bitmap}; later bits stay zero. */
  static void setValid(MemorySegment bitmap, long rows) {
    bitmap.asSlice(0, rows >>> 3).fill((byte) -1);
    if ((rows & 7) != 0) {
      bitmap.set(ValueLayout.JAVA_BYTE, rows >>> 3, (byte) ((1 << (rows & 7)) - 1));
    }
  }

  /** The live exported streams and arrays of the process; never blocks. */
  static long liveExportCount() {
    return LIVE_EXPORTS.get();
  }

  static void liveExportStarted() {
    LIVE_EXPORTS.incrementAndGet();
  }

  static void liveExportEnded() {
    LIVE_EXPORTS.decrementAndGet();
  }
}
