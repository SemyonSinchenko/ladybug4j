package io.github.semyonsinchenko.ladybug4j.main.client;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.NativeLayouts;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryLimitExceededException;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryManager;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryPool;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemorySizes;
import io.github.semyonsinchenko.ladybug4j.common.support.Placeholder;
import io.github.semyonsinchenko.ladybug4j.main.Database;
import io.github.semyonsinchenko.ladybug4j.main.MainContracts;
import io.github.semyonsinchenko.ladybug4j.main.QueryResult;
import io.github.semyonsinchenko.ladybug4j.processor.QueryExecutionException;
import io.github.semyonsinchenko.ladybug4j.processor.ResultBatch;
import io.github.semyonsinchenko.ladybug4j.processor.ResultBatch.PublishedBuffer;
import io.github.semyonsinchenko.ladybug4j.processor.ResultHolder;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;
import org.apache.arrow.c.ArrowArrayStream;
import org.apache.arrow.c.Data;
import org.apache.arrow.c.jni.JniLoader;
import org.apache.arrow.memory.BufferAllocator;
import org.apache.arrow.memory.RootAllocator;
import org.apache.arrow.vector.types.DateUnit;
import org.apache.arrow.vector.types.FloatingPointPrecision;
import org.apache.arrow.vector.types.pojo.ArrowType;
import org.apache.arrow.vector.types.pojo.Field;
import org.apache.arrow.vector.types.pojo.FieldType;
import org.apache.arrow.vector.types.pojo.Schema;

/**
 * The Arrow C Data Interface export mapping of compatibility level A0: the one Arrow type of each
 * exportable logical type, and whether its buffers cross as views of the result batches' own
 * buffers or as a counted copy. {@code STRING} is {@code large_utf8}, not native {@code v0.22.1}'s
 * {@code utf8}, because result strings use {@code int64} offsets; the contract's {@code
 * Types.ArrowFormat} keeps recording native's format. Every logical type that can reach a result
 * column has a mapping; {@link #requireExportable} enforces that at prepare.
 *
 * <p>Native counterpart: {@code ArrowConverter} in {@code src/include/common/arrow/
 * arrow_converter.h}.
 *
 * <p>Lifetime: stateless apart from two process-wide values: the export allocator, which accounts
 * Arrow's bookkeeping and the exported views and owns no data (views never free the bytes they
 * cover, and {@code MemoryManager} remains the budget authority), and the count of live exported
 * streams and arrays. Both are process-wide because exports may outlive their session and their
 * database; the JVM must outlive every live export.
 */
public final class ArrowExport {

  /** How the buffers of an exported type reach the consumer. */
  public enum Copy {
    /** Views of the result batches' own buffers. */
    ZERO_COPY,
    /** One copy per exported batch, counted as {@code CopyReason.INTEROP}. */
    INTEROP
  }

  /** The export of one logical type: its C Data format string, Arrow type, and copy class. */
  public record Mapping(String format, ArrowType arrowType, Copy copy) {}

  private static final BufferAllocator ALLOCATOR = new RootAllocator(Long.MAX_VALUE);

  /**
   * The live exported streams, from their export until their release, and arrays, from their {@code
   * get_next} until their last release. Carries a count only, no ownership.
   */
  private static final AtomicLong LIVE_EXPORTS = new AtomicLong();

  private ArrowExport() {}

  /** The export mapping of {@code type}, or {@code null} when the type is not exportable. */
  public static Mapping mapping(LogicalTypeId type) {
    return switch (type) {
      case INT64 -> new Mapping("l", new ArrowType.Int(64, true), Copy.ZERO_COPY);
      case INT32 -> new Mapping("i", new ArrowType.Int(32, true), Copy.ZERO_COPY);
      case INT16 -> new Mapping("s", new ArrowType.Int(16, true), Copy.ZERO_COPY);
      case INT8 -> new Mapping("c", new ArrowType.Int(8, true), Copy.ZERO_COPY);
      case UINT64 -> new Mapping("L", new ArrowType.Int(64, false), Copy.ZERO_COPY);
      case UINT32 -> new Mapping("I", new ArrowType.Int(32, false), Copy.ZERO_COPY);
      case UINT16 -> new Mapping("S", new ArrowType.Int(16, false), Copy.ZERO_COPY);
      case UINT8 -> new Mapping("C", new ArrowType.Int(8, false), Copy.ZERO_COPY);
      // Native ArrowConverter exports INT128 as decimal128(38, 0): the same 16 bytes.
      case INT128 -> new Mapping("d:38,0", new ArrowType.Decimal(38, 0, 128), Copy.ZERO_COPY);
      case DOUBLE ->
          new Mapping(
              "g", new ArrowType.FloatingPoint(FloatingPointPrecision.DOUBLE), Copy.ZERO_COPY);
      case FLOAT ->
          new Mapping(
              "f", new ArrowType.FloatingPoint(FloatingPointPrecision.SINGLE), Copy.ZERO_COPY);
      case DATE -> new Mapping("tdD", new ArrowType.Date(DateUnit.DAY), Copy.ZERO_COPY);
      case BOOL -> new Mapping("b", ArrowType.Bool.INSTANCE, Copy.INTEROP);
      case STRING -> new Mapping("U", ArrowType.LargeUtf8.INSTANCE, Copy.ZERO_COPY);
      case INTERNAL_ID -> new Mapping("+s", ArrowType.Struct.INSTANCE, Copy.ZERO_COPY);
      case ANY,
          NODE,
          REL,
          RECURSIVE_REL,
          SERIAL,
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
   * Checks that every column of {@code names} and {@code types} has an export mapping.
   *
   * @throws io.github.semyonsinchenko.ladybug4j.common.support.UnsupportedFeatureException {@code
   *     LBJ-main-arrow-export-type} naming the first column without one
   */
  public static void requireExportable(List<String> names, List<LogicalTypeId> types) {
    for (int c = 0; c < names.size(); c++) {
      if (mapping(types.get(c)) == null) {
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
   * The schema of columns {@code names} of logical types {@code types}, in order. Every field is
   * nullable; an {@code INTERNAL_ID} field is a struct of the non-nullable {@code int64} children
   * {@code offset} and {@code table}.
   *
   * @throws io.github.semyonsinchenko.ladybug4j.common.support.UnsupportedFeatureException {@code
   *     LBJ-main-arrow-export-type} naming the first column without a mapping
   */
  static Schema schema(List<String> names, List<LogicalTypeId> types) {
    requireExportable(names, types);
    List<Field> fields = new ArrayList<>(names.size());
    for (int c = 0; c < names.size(); c++) {
      LogicalTypeId type = types.get(c);
      List<Field> children = null;
      if (type == LogicalTypeId.INTERNAL_ID) {
        children = List.of(idChild("offset"), idChild("table"));
      }
      fields.add(new Field(names.get(c), FieldType.nullable(mapping(type).arrowType()), children));
    }
    return new Schema(fields);
  }

  private static Field idChild(String name) {
    return new Field(name, FieldType.notNullable(new ArrowType.Int(64, true)), null);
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
   *     LBJ-main-arrow-export-type} for a column without an export mapping
   * @throws ClientException with code {@code LBJ-main-arrow-jni-load} if the Arrow C Data JNI
   *     library cannot be loaded. On every failure {@code result} stays with the caller as it was
   */
  public static void exportStream(
      QueryResult result, Database database, long arrowArrayStreamAddress) {
    if (arrowArrayStreamAddress == 0) {
      throw new IllegalArgumentException("the ArrowArrayStream address is zero");
    }
    result.claimExport();
    ResultStreamReader reader;
    try {
      reader = resultStream(result, database.memory());
    } catch (Throwable failure) {
      result.unclaimExport();
      throw failure;
    }
    try {
      Data.exportArrayStream(allocator(), reader, ArrowArrayStream.wrap(arrowArrayStreamAddress));
    } catch (Throwable failure) {
      abandon(reader);
      result.unclaimExport();
      throw failure;
    }
    result.markLiveExport();
    reader.export().commit();
  }

  /** Closes an export the consumer never received; its source stays with the caller. */
  static void abandon(ResultStreamReader reader) {
    reader.export().abandon(false);
    try {
      reader.close();
    } catch (Exception | Error closeFailure) {
      if (closeFailure instanceof VirtualMachineError error) {
        throw error;
      }
      // The export above already closed everything it holds.
    }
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
   * @throws ClientException with code {@code LBJ-main-arrow-jni-load} when the Arrow C Data JNI
   *     library cannot be loaded
   */
  static ResultStreamReader resultStream(QueryResult result, MemoryManager memory) {
    List<String> names = new ArrayList<>(result.columnCount());
    List<LogicalTypeId> types = new ArrayList<>(result.columnCount());
    for (int c = 0; c < result.columnCount(); c++) {
      names.add(result.columnName(c));
      types.add(result.columnType(c));
    }
    return resultStream(names, types, result::next, result::detach, result.holder(), memory);
  }

  /**
   * The stream of the batches {@code next} yields until it returns {@code null}, as {@link
   * #resultStream(QueryResult, MemoryManager)} describes; {@code release} lets go of the source
   * when the stream is released, and {@code holder} reserves the batches' and the export's bytes.
   */
  static ResultStreamReader resultStream(
      List<String> names,
      List<LogicalTypeId> types,
      Supplier<ResultBatch> next,
      Runnable release,
      ResultHolder holder,
      MemoryManager memory) {
    Schema schema = schema(names, types);
    ensureLoaded();
    holder.acquire();
    ExportedResult export =
        new ExportedResult(memory, new LiveSource(next, release, types), holder, allocator());
    return new ResultStreamReader(allocator(), schema, export);
  }

  /** The batches of a running query, converted to exported columns one batch at a time. */
  private static final class LiveSource implements BatchSource {

    private final Supplier<ResultBatch> next;
    private final Runnable release;
    private final List<LogicalTypeId> types;

    LiveSource(Supplier<ResultBatch> next, Runnable release, List<LogicalTypeId> types) {
      this.next = next;
      this.release = release;
      this.types = List.copyOf(types);
    }

    @Override
    public ResultStreamReader.Table next(ExportedResult.Batch into) {
      ResultBatch batch = next.get();
      if (batch == null) {
        return null;
      }
      ResultBatch.Published published;
      try {
        published = batch.publish();
      } finally {
        // The retains keep the bytes; the batch's own buffers and token go now.
        batch.close();
      }
      into.addRetains(published.retains());
      try {
        return table(published, types, into);
      } catch (RuntimeException failure) {
        throw managed(failure);
      }
    }

    @Override
    public void release() {
      release.run();
    }
  }

  private static ResultStreamReader.Table table(
      ResultBatch.Published published, List<LogicalTypeId> types, ExportedResult.Batch into) {
    long rows = published.rows();
    List<ResultStreamReader.Column> columns = new ArrayList<>(published.columns().size());
    for (int c = 0; c < published.columns().size(); c++) {
      ResultBatch.PublishedColumn column = published.columns().get(c);
      ResultStreamReader.Column exported =
          switch (column.form()) {
            case FIXED ->
                new ResultStreamReader.Column(
                    fixedLayout(column.width(), types.get(c)),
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
              yield new ResultStreamReader.Column(
                  ResultStreamReader.Layout.BITS, column.validity(), bits, null, null, null, 0);
            }
            case STRING ->
                new ResultStreamReader.Column(
                    ResultStreamReader.Layout.LARGE_UTF8,
                    column.validity(),
                    column.bytes(),
                    column.offsets(),
                    null,
                    null,
                    column.stringBytes());
            case INTERNAL_ID ->
                // Published internal IDs hold table IDs in values and node offsets in offsets.
                new ResultStreamReader.Column(
                    ResultStreamReader.Layout.ID_STRUCT,
                    column.validity(),
                    column.offsets(),
                    null,
                    column.values(),
                    into.childValidity(rows),
                    0);
          };
      columns.add(exported);
    }
    return new ResultStreamReader.Table(rows, columns);
  }

  private static ResultStreamReader.Layout fixedLayout(int width, LogicalTypeId type) {
    return switch (width) {
      case 16 -> ResultStreamReader.Layout.FIXED_16;
      case 8 -> ResultStreamReader.Layout.FIXED_8;
      case 4 -> ResultStreamReader.Layout.FIXED_4;
      case 2 -> ResultStreamReader.Layout.FIXED_2;
      case 1 -> ResultStreamReader.Layout.FIXED_1;
      default ->
          throw new IllegalStateException(
              "a " + type + " result column has values of " + width + " bytes");
    };
  }

  /**
   * A new {@code CLIENT_RESULTS} holder {@code name} with the database's per-query limit, for an
   * export of a session table; the caller holds its first token.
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
              new MemoryMetrics());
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

  /** The process-wide allocator of exported views and of Arrow's C structs and private data. */
  static BufferAllocator allocator() {
    return ALLOCATOR;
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

  /**
   * Loads the C Data JNI library on the first export; a failure surfaces before any stream is
   * touched.
   *
   * @throws ClientException with code {@code LBJ-main-arrow-jni-load}, naming {@code
   *     java.io.tmpdir}, the directory the library is extracted into, and whether it exists and is
   *     writable
   */
  static void ensureLoaded() {
    try {
      JniLoader.get().ensureLoaded();
    } catch (RuntimeException | LinkageError failure) {
      throw jniLoadFailure(failure);
    }
  }

  /** The named client failure of loading the Arrow C Data JNI library. */
  static ClientException jniLoadFailure(Throwable failure) {
    String directory = System.getProperty("java.io.tmpdir");
    Path path = directory == null ? null : Path.of(directory);
    boolean exists = path != null && Files.isDirectory(path);
    boolean writable = exists && Files.isWritable(path);
    return new ClientException(
        MainContracts.ARROW_JNI_LOAD,
        MainContracts.ARROW_JNI_LOAD
            + ": the Arrow C Data JNI library could not be extracted or loaded from"
            + " java.io.tmpdir '"
            + directory
            + "' (exists: "
            + exists
            + ", writable: "
            + writable
            + "): "
            + failure);
  }
}
