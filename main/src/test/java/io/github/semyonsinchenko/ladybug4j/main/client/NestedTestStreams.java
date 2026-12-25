package io.github.semyonsinchenko.ladybug4j.main.client;

import io.github.semyonsinchenko.ladybug4j.api.ClientErrorCodes;
import io.github.semyonsinchenko.ladybug4j.api.ClientException;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryManager;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType.StructField;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunkState;
import io.github.semyonsinchenko.ladybug4j.common.vector.NestedVectors;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorView;
import io.github.semyonsinchenko.ladybug4j.processor.result.ResultBatch;
import io.github.semyonsinchenko.ladybug4j.processor.result.ResultHolder;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;
import org.apache.arrow.c.ArrowArrayStream;
import org.apache.arrow.c.Data;

/**
 * Test support: exports a deterministic stream of internally constructed nested result batches, so
 * the Java and Python bridge stress tests can exercise nested Arrow arrays while SQL binding still
 * rejects nested types. It lives in the test sources, never in the fat jar; the {@code pythonTest}
 * task copies its classes into {@code build/python/test-classes}, which the Python test harness
 * alone appends to the embedded JVM's class path. It uses only classes of the fat jar, and
 * package-private client classes, so it must load in this package from the same class loader.
 *
 * <p>The schema is fixed, {@link #NAMES} of {@link #TYPES}; global row {@code r} holds:
 *
 * <ul>
 *   <li>{@code id}: {@code r};
 *   <li>{@code ints}: null when {@code r % 5 == 4}, else {@code [10r, 10r + 1, ...]} of length
 *       {@code r % 4};
 *   <li>{@code pair}: null when {@code r % 7 == 6}, else {@code {flag, items}} with {@code flag}
 *       null when {@code r % 3 == 0} and else {@code r % 2 == 0}, and {@code items} {@code [r, r +
 *       1, ...]} of length {@code r % 3};
 *   <li>{@code choice}: member {@code i} = {@code r} for even {@code r}, null when {@code r % 11 ==
 *       10}; member {@code s} = {@code "s<r>"} for odd {@code r};
 *   <li>{@code words}: null when {@code r % 6 == 5}, else {@code ["w<r>", "x<r>"]} with the second
 *       element null when {@code r % 4 == 0}.
 * </ul>
 *
 * <p>Batches are built lazily, one per {@code get_next}, under a {@code CLIENT_RESULTS} holder of
 * the session's database, with the same publication, accounting, and release rules as a query
 * export; releasing the stream early drops the batches not yet built.
 */
public final class NestedTestStreams {

  /** The column names of every exported batch. */
  public static final List<String> NAMES = List.of("id", "ints", "pair", "choice", "words");

  /** The complete column types of every exported batch. */
  public static final List<LogicalType> TYPES =
      List.of(
          LogicalType.INT64,
          LogicalType.list(LogicalType.INT64),
          LogicalType.struct(
              List.of(
                  new StructField("flag", LogicalType.BOOL),
                  new StructField("items", LogicalType.list(LogicalType.INT64)))),
          LogicalType.union(
              List.of(
                  new StructField("i", LogicalType.INT64),
                  new StructField("s", LogicalType.STRING))),
          LogicalType.array(LogicalType.STRING, 2));

  private NestedTestStreams() {}

  /**
   * Exports {@code batches} batches of {@code rows} rows into the consumer-allocated {@code
   * ArrowArrayStream} at {@code arrowArrayStreamAddress}.
   *
   * @throws ClientException as the session's exports fail; the address is then untouched
   */
  public static void export(
      ClientSession session, long arrowArrayStreamAddress, int batches, int rows) {
    if (arrowArrayStreamAddress == 0) {
      throw new ClientException(
          ClientErrorCodes.INVALID_ARGUMENT, "the Arrow stream address is zero");
    }
    if (batches < 0 || rows < 1 || rows > 16_384) {
      throw new ClientException(
          ClientErrorCodes.INVALID_ARGUMENT, batches + " batches of " + rows + " rows");
    }
    try {
      MemoryManager memory = session.database().memory();
      ResultHolder holder = ArrowExport.openHolder(memory, "nested test stream");
      AtomicBoolean released = new AtomicBoolean();
      Runnable release =
          () -> {
            if (released.compareAndSet(false, true)) {
              holder.release();
            }
          };
      int[] next = {0};
      Supplier<ResultBatch> source =
          () -> next[0] < batches ? batch(holder, (long) next[0]++ * rows, rows) : null;
      ResultStreamReader reader;
      try {
        reader = ArrowExport.resultStream(NAMES, TYPES, source, release, holder, memory);
      } catch (RuntimeException | Error failure) {
        release.run();
        throw failure;
      }
      try {
        Data.exportArrayStream(
            ArrowExport.allocator(), reader, ArrowArrayStream.wrap(arrowArrayStreamAddress));
      } catch (Throwable failure) {
        ArrowExport.abandon(reader);
        release.run();
        throw failure;
      }
      holder.governor().holder().markLiveExport();
      reader.export().commit();
    } catch (Throwable failure) {
      throw ClientErrors.map(failure);
    }
  }

  /** One batch of global rows {@code [first, first + rows)}, under {@code holder}. */
  static ResultBatch batch(ResultHolder holder, long first, int rows) {
    try (MemoryScope scope = MemoryScope.create("nested test batch", ScopeRole.QUERY)) {
      DataChunkState state = DataChunkState.create(rows, holder.governor(), scope);
      ValueVector[] vectors = new ValueVector[TYPES.size()];
      try {
        VectorView[] views = new VectorView[vectors.length];
        for (int c = 0; c < vectors.length; c++) {
          vectors[c] =
              ValueVector.allocate(
                  NestedVectors.layoutOf(TYPES.get(c)), rows, state, holder.governor(), scope, 0);
        }
        for (int i = 0; i < rows; i++) {
          write(vectors, i, first + i);
        }
        for (int c = 0; c < vectors.length; c++) {
          vectors[c].setBaseAndCount(0, rows);
          views[c] = vectors[c].view();
        }
        return ResultBatch.collect(NAMES, TYPES, views, rows, holder);
      } finally {
        for (ValueVector vector : vectors) {
          if (vector != null) {
            vector.close();
          }
        }
        state.close();
      }
    }
  }

  private static void write(ValueVector[] vectors, int i, long r) {
    if (vectors[0].layout().nullable()) {
      vectors[0].setNonNull(i);
    }
    vectors[0].setLong(i, r);
    writeList(vectors[1], i, r % 5 == 4 ? -1 : (int) (r % 4), 10 * r);

    ValueVector pair = vectors[2];
    ValueVector flag = pair.child(0);
    ValueVector items = pair.child(1);
    if (r % 7 == 6) {
      pair.setNull(i);
      flag.setNull(i);
      writeList(items, i, -1, 0);
    } else {
      pair.setNonNull(i);
      if (r % 3 == 0) {
        flag.setNull(i);
      } else {
        flag.setNonNull(i);
        flag.setBoolean(i, r % 2 == 0);
      }
      writeList(items, i, (int) (r % 3), r);
    }

    ValueVector choice = vectors[3];
    int tag = r % 2 == 0 ? 0 : 1;
    ValueVector member = choice.child(tag);
    int offset = member.count();
    choice.ensureChildCapacity(tag, offset + 1);
    if (tag == 0) {
      if (r % 11 == 10) {
        member.setNull(offset);
      } else {
        member.setNonNull(offset);
        member.setLong(offset, r);
      }
    } else {
      member.setNonNull(offset);
      member.appendUtf8(offset, ("s" + r).getBytes(StandardCharsets.UTF_8));
    }
    member.setBaseAndCount(0, offset + 1);
    choice.setUnionRow(i, (byte) tag, offset);

    ValueVector words = vectors[4];
    ValueVector elements = words.child(0);
    if (r % 6 == 5) {
      words.setNull(i);
      writeString(elements, 2 * i, null);
      writeString(elements, 2 * i + 1, null);
    } else {
      words.setNonNull(i);
      writeString(elements, 2 * i, "w" + r);
      writeString(elements, 2 * i + 1, r % 4 == 0 ? null : "x" + r);
    }
  }

  /**
   * Writes list row {@code i}: null for a negative {@code length}, else values from {@code from}.
   */
  private static void writeList(ValueVector list, int i, int length, long from) {
    ValueVector child = list.child(0);
    int start = child.count();
    int size = Math.max(length, 0);
    list.ensureChildCapacity(0, start + size);
    for (int k = 0; k < size; k++) {
      child.setNonNull(start + k);
      child.setLong(start + k, from + k);
    }
    child.setBaseAndCount(0, start + size);
    if (length < 0) {
      list.setNull(i);
    } else {
      list.setNonNull(i);
    }
    list.setListOffset(i, start);
    list.setListOffset(i + 1, start + size);
  }

  private static void writeString(ValueVector strings, int row, String value) {
    if (value == null) {
      strings.setNull(row);
      strings.appendUtf8(row, new byte[0]);
    } else {
      strings.setNonNull(row);
      strings.appendUtf8(row, value.getBytes(StandardCharsets.UTF_8));
    }
  }
}
