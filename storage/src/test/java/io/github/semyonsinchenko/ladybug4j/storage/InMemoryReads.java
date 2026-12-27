package io.github.semyonsinchenko.ladybug4j.storage;

import io.github.semyonsinchenko.ladybug4j.common.contract.Limits;
import io.github.semyonsinchenko.ladybug4j.common.contract.NativeFormat;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorView;
import io.github.semyonsinchenko.ladybug4j.storage.spi.ReadSnapshot;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * Test-side helpers for in-memory table reads: one generous governor and scope, a read snapshot of
 * a quiescent one-page file that holds no database content (in-memory scans read no file), output
 * and bound chunks, and a reader turning a published batch into Java values for comparisons.
 */
final class InMemoryReads {

  static final MemoryGovernor GOVERNOR = new MemoryGovernor(1L << 32, new MemoryMetrics());

  static final MemoryScope SCOPE = MemoryScope.create("in-memory-test-reads", ScopeRole.QUERY);

  static final GovernedMemory MEMORY = new GovernedMemory(GOVERNOR, SCOPE);

  private static final PageFile QUIESCENT = openQuiescentFile();

  private InMemoryReads() {}

  private static PageFile openQuiescentFile() {
    try {
      Path path = Files.createTempFile("ladybug4j-in-memory-reads", ".db");
      path.toFile().deleteOnExit();
      Files.write(path, new byte[NativeFormat.PAGE_SIZE]);
      // An hour-old file: open does not wait for the fingerprint's racy window.
      Files.setLastModifiedTime(
          path, FileTime.fromMillis(System.currentTimeMillis() - TimeUnit.HOURS.toMillis(1)));
      return PageFile.open(path);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  /** A read snapshot for in-memory scans, which accept and ignore it. */
  static ReadSnapshot snapshot() {
    return QUIESCENT.acquireReadSnapshot();
  }

  /** An open output chunk carrying one vector per layout. */
  static DataChunk chunk(List<VectorLayout> layouts) {
    DataChunk chunk = DataChunk.create(Limits.DEFAULT_VECTOR_CAPACITY, GOVERNOR, SCOPE);
    for (int slot = 0; slot < layouts.size(); slot++) {
      chunk.setVector(
          slot,
          ValueVector.allocate(
              layouts.get(slot), chunk.capacity(), chunk.state(), GOVERNOR, SCOPE));
    }
    return chunk;
  }

  /** A bound chunk selecting every row: internal IDs of {@code tableId} at {@code offsets}. */
  static DataChunk bound(long tableId, long... offsets) {
    DataChunk bound = chunk(List.of(VectorLayout.internalId()));
    bound.reset(offsets.length);
    VectorView ids = bound.vector(0).openWriteView(0, offsets.length);
    for (int i = 0; i < offsets.length; i++) {
      ids.setId(i, tableId, offsets[i]);
    }
    bound.selectAll(offsets.length);
    bound.vector(0).setBaseAndCount(0, offsets.length);
    return bound;
  }

  /**
   * The published rows of {@code chunk} as Java values: internal IDs as {@code "table:offset"},
   * fixed-width values as {@code Long} of their raw bits, Booleans, strings decoded from their
   * UTF-8 bytes, and {@code null} for an invalid row.
   */
  static List<List<Object>> rows(DataChunk chunk) {
    List<List<Object>> rows = new ArrayList<>();
    for (int row = 0; row < chunk.rowCount(); row++) {
      List<Object> values = new ArrayList<>();
      for (int slot = 0; slot < chunk.vectorSlots(); slot++) {
        values.add(value(chunk.vector(slot), row));
      }
      rows.add(values);
    }
    return rows;
  }

  private static Object value(ValueVector vector, int row) {
    VectorView view = vector.view();
    VectorLayout layout = vector.layout();
    if (view.mayHaveNulls() && !view.isValid(row)) {
      return null;
    }
    return switch (layout.form()) {
      case INTERNAL_ID -> view.tableIdAt(row) + ":" + view.offsetAt(row);
      case BOOLEAN -> view.getBoolean(row);
      case UTF8 -> {
        long start = view.utf8Start(row);
        byte[] bytes = new byte[(int) (view.utf8End(row) - start)];
        java.lang.foreign.MemorySegment.copy(
            view.data(), java.lang.foreign.ValueLayout.JAVA_BYTE, start, bytes, 0, bytes.length);
        yield new String(bytes, StandardCharsets.UTF_8);
      }
      case FIXED_WIDTH ->
          switch (layout.byteWidth()) {
            case 1 -> (long) view.getByte(row);
            case 2 -> (long) view.getShort(row);
            case 4 -> (long) view.getInt(row);
            case 8 -> view.getLong(row);
            default -> throw new IllegalStateException("width " + layout.byteWidth());
          };
      case LIST, FIXED_LIST, STRUCT, DENSE_UNION, UNSUPPORTED ->
          throw new IllegalStateException("unsupported layout");
    };
  }
}
