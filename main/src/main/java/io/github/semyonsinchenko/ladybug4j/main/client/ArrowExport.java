package io.github.semyonsinchenko.ladybug4j.main.client;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.NativeLayouts;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.memory.CopyReason;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryLimitExceededException;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryManager;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryPool;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemorySizes;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.support.Placeholder;
import io.github.semyonsinchenko.ladybug4j.main.MainContracts;
import io.github.semyonsinchenko.ladybug4j.main.QueryResult;
import io.github.semyonsinchenko.ladybug4j.processor.CollectedTable.PublishedBuffer;
import io.github.semyonsinchenko.ladybug4j.processor.CollectedTable.PublishedColumn;
import io.github.semyonsinchenko.ladybug4j.processor.CollectedTable.PublishedTable;
import io.github.semyonsinchenko.ladybug4j.processor.QueryExecutionException;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;
import org.apache.arrow.c.jni.JniLoader;
import org.apache.arrow.memory.BufferAllocator;
import org.apache.arrow.memory.RootAllocator;
import org.apache.arrow.vector.types.DateUnit;
import org.apache.arrow.vector.types.pojo.ArrowType;
import org.apache.arrow.vector.types.pojo.Field;
import org.apache.arrow.vector.types.pojo.FieldType;
import org.apache.arrow.vector.types.pojo.Schema;

/**
 * The Arrow C Data Interface export mapping of compatibility level A0: the one Arrow type of each
 * exportable logical type, and whether its buffers cross as views of the result's own buffers or as
 * a counted copy. {@code STRING} is {@code large_utf8}, not native {@code v0.21.1}'s {@code utf8},
 * because result strings use {@code int64} offsets; the contract's {@code Types.ArrowFormat} keeps
 * recording native's format.
 *
 * <p>Native counterpart: {@code ArrowConverter} in {@code src/include/common/arrow/
 * arrow_converter.h}.
 *
 * <p>Lifetime: stateless apart from the process-wide export allocator, which accounts Arrow's
 * bookkeeping and the exported views and owns no data: views never free the bytes they cover, and
 * {@code MemoryManager} remains the budget authority. It is process-wide because exports may
 * outlive their session and their database; the JVM must outlive every live export.
 */
public final class ArrowExport {

  /** How the buffers of an exported type reach the consumer. */
  public enum Copy {
    /** Views of the result's own buffers. */
    ZERO_COPY,
    /** One copy per exported result, counted as {@code CopyReason.INTEROP}. */
    INTEROP
  }

  /** The export of one logical type: its C Data format string, Arrow type, and copy class. */
  public record Mapping(String format, ArrowType arrowType, Copy copy) {}

  private static final BufferAllocator ALLOCATOR = new RootAllocator(Long.MAX_VALUE);

  private ArrowExport() {}

  /** The export mapping of {@code type}, or {@code null} when the type is not exportable. */
  public static Mapping mapping(LogicalTypeId type) {
    return switch (type) {
      case INT64 -> new Mapping("l", new ArrowType.Int(64, true), Copy.ZERO_COPY);
      case INT32 -> new Mapping("i", new ArrowType.Int(32, true), Copy.ZERO_COPY);
      case DATE -> new Mapping("tdD", new ArrowType.Date(DateUnit.DAY), Copy.ZERO_COPY);
      case BOOL -> new Mapping("b", ArrowType.Bool.INSTANCE, Copy.INTEROP);
      case STRING -> new Mapping("U", ArrowType.LargeUtf8.INSTANCE, Copy.ZERO_COPY);
      case INTERNAL_ID -> new Mapping("+s", ArrowType.Struct.INSTANCE, Copy.ZERO_COPY);
      case ANY,
          NODE,
          REL,
          RECURSIVE_REL,
          SERIAL,
          INT16,
          INT8,
          UINT64,
          UINT32,
          UINT16,
          UINT8,
          INT128,
          DOUBLE,
          FLOAT,
          TIMESTAMP,
          TIMESTAMP_SEC,
          TIMESTAMP_MS,
          TIMESTAMP_NS,
          TIMESTAMP_TZ,
          INTERVAL,
          DECIMAL,
          UINT128,
          BLOB,
          LIST,
          ARRAY,
          STRUCT,
          MAP,
          UNION,
          POINTER,
          UUID,
          JSON ->
          null;
    };
  }

  /**
   * The schema of columns {@code names} of logical types {@code types}, in order. Every field is
   * nullable; an {@code INTERNAL_ID} field is a struct of the non-nullable {@code int64} children
   * {@code offset} and {@code table}.
   *
   * @throws io.github.semyonsinchenko.ladybug4j.common.support.UnsupportedFeatureException {@code
   *     LBJ-main-arrow-export-type} naming the first column without a mapping
   */
  static Schema schema(List<String> names, List<LogicalTypeId> types) {
    List<Field> fields = new ArrayList<>(names.size());
    for (int c = 0; c < names.size(); c++) {
      LogicalTypeId type = types.get(c);
      Mapping mapping = mapping(type);
      if (mapping == null) {
        throw Placeholder.fail(
            MainContracts.ARROW_EXPORT_TYPE,
            "column '" + names.get(c) + "' has logical type " + type + ", which has no export");
      }
      List<Field> children = null;
      if (type == LogicalTypeId.INTERNAL_ID) {
        children = List.of(idChild("offset"), idChild("table"));
      }
      fields.add(new Field(names.get(c), FieldType.nullable(mapping.arrowType()), children));
    }
    return new Schema(fields);
  }

  private static Field idChild(String name) {
    return new Field(name, FieldType.notNullable(new ArrowType.Int(64, true)), null);
  }

  /**
   * The stream of {@code result}'s rows: the views cover the result's own buffers, except one
   * export-owned packed bitmap per {@code BOOL} column of each worker table, counted once as an
   * interop copy, and one all-valid bitmap per worker table for internal-ID children. The result
   * stays with the caller until {@link ExportedResult#commit}; any failure closes everything the
   * export took and leaves the result as it was.
   *
   * @throws io.github.semyonsinchenko.ladybug4j.common.support.UnsupportedFeatureException {@code
   *     LBJ-main-arrow-export-type} before anything is allocated
   * @throws QueryExecutionException {@link QueryExecutionException#MEMORY_LIMIT} if the export's
   *     own bytes are denied
   */
  static ResultStreamReader resultStream(QueryResult result, MemoryManager memory) {
    List<String> names = new ArrayList<>(result.columnCount());
    List<LogicalTypeId> types = new ArrayList<>(result.columnCount());
    for (int c = 0; c < result.columnCount(); c++) {
      names.add(result.columnName(c));
      types.add(result.columnType(c));
    }
    return resultStream(
        names, types, result::publish, "export " + result.executionId(), result, memory);
  }

  /**
   * The stream of the rows that {@code publish} publishes, as {@link #resultStream(QueryResult,
   * MemoryManager)} describes, under the {@code CLIENT_RESULTS} holder {@code name}; {@code source}
   * is what the export closes with its last release once committed.
   */
  static ResultStreamReader resultStream(
      List<String> names,
      List<LogicalTypeId> types,
      Supplier<List<PublishedTable>> publish,
      String name,
      AutoCloseable source,
      MemoryManager memory) {
    Schema schema = schema(names, types);
    ensureLoaded();
    ExportedResult export = open(memory, source, name);
    try {
      List<PublishedTable> published = publish.get();
      for (PublishedTable table : published) {
        export.addRetains(table.retains());
      }
      List<ResultStreamReader.Table> tables = new ArrayList<>(published.size());
      for (PublishedTable table : published) {
        tables.add(table(table, types, export));
      }
      return new ResultStreamReader(allocator(), schema, tables, export);
    } catch (RuntimeException | Error failure) {
      export.abandon(false);
      throw managed(failure);
    }
  }

  private static ResultStreamReader.Table table(
      PublishedTable table, List<LogicalTypeId> types, ExportedResult export) {
    long rows = table.rows();
    List<ResultStreamReader.Column> columns = new ArrayList<>(table.columns().size());
    PublishedBuffer childValidity = null;
    for (int c = 0; c < table.columns().size(); c++) {
      PublishedColumn column = table.columns().get(c);
      ResultStreamReader.Column exported =
          switch (column.form()) {
            case FIXED ->
                new ResultStreamReader.Column(
                    fixedLayout(column.width(), types.get(c)),
                    column.validity(),
                    column.values(),
                    null,
                    null,
                    null);
            case BOOLEAN -> {
              PublishedBuffer bits = export.allocate(bitmapBytes(rows));
              packBits(column.values().segment(), bits.segment(), rows);
              export.metrics().recordCopy(CopyReason.INTEROP, (rows + 7) >>> 3);
              yield new ResultStreamReader.Column(
                  ResultStreamReader.Layout.BITS, column.validity(), bits, null, null, null);
            }
            case STRING ->
                new ResultStreamReader.Column(
                    ResultStreamReader.Layout.LARGE_UTF8,
                    column.validity(),
                    column.bytes(),
                    column.offsets(),
                    null,
                    null);
            case INTERNAL_ID -> {
              if (childValidity == null) {
                childValidity = export.allocate(bitmapBytes(rows));
                setValid(childValidity.segment(), rows);
              }
              // Published internal IDs hold table IDs in values and node offsets in offsets.
              yield new ResultStreamReader.Column(
                  ResultStreamReader.Layout.ID_STRUCT,
                  column.validity(),
                  column.offsets(),
                  null,
                  column.values(),
                  childValidity);
            }
          };
      columns.add(exported);
    }
    return new ResultStreamReader.Table(rows, columns);
  }

  private static ResultStreamReader.Layout fixedLayout(int width, LogicalTypeId type) {
    return switch (width) {
      case 8 -> ResultStreamReader.Layout.FIXED_8;
      case 4 -> ResultStreamReader.Layout.FIXED_4;
      default ->
          throw new IllegalStateException(
              "a " + type + " result column has values of " + width + " bytes");
    };
  }

  /**
   * An export of {@code source} under a new {@code CLIENT_RESULTS} holder {@code name} with the
   * database's per-query limit.
   */
  static ExportedResult open(MemoryManager memory, AutoCloseable source, String name) {
    MemoryGovernor governor;
    try {
      governor =
          MemoryGovernor.child(
              memory,
              MemoryPool.CLIENT_RESULTS,
              name,
              memory.queryLimitBytes(),
              0,
              new MemoryMetrics());
    } catch (RuntimeException failure) {
      throw managed(failure);
    }
    return new ExportedResult(
        memory, source, governor, MemoryScope.create(name, ScopeRole.RESULT), allocator());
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

  /** The process-wide allocator of exported views and of Arrow's C structs and private data. */
  static BufferAllocator allocator() {
    return ALLOCATOR;
  }

  /**
   * Loads the C Data JNI library on the first export; a failure surfaces before any stream is
   * touched.
   */
  static void ensureLoaded() {
    JniLoader.get().ensureLoaded();
  }
}
