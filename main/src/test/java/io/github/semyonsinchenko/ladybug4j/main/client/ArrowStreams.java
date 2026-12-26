package io.github.semyonsinchenko.ladybug4j.main.client;

import io.github.semyonsinchenko.ladybug4j.common.memory.ArrowCData;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.function.LongConsumer;
import org.apache.arrow.c.ArrowArrayStream;
import org.apache.arrow.c.ArrowSchema;
import org.apache.arrow.c.Data;
import org.apache.arrow.memory.BufferAllocator;
import org.apache.arrow.memory.RootAllocator;
import org.apache.arrow.vector.BigIntVector;
import org.apache.arrow.vector.BitVector;
import org.apache.arrow.vector.FieldVector;
import org.apache.arrow.vector.LargeVarCharVector;
import org.apache.arrow.vector.VectorSchemaRoot;
import org.apache.arrow.vector.ipc.ArrowReader;
import org.apache.arrow.vector.types.pojo.Field;

/**
 * A consumer for tests: allocates only the {@code ArrowArrayStream} base struct, as the C Data
 * Interface prescribes, lets Ladybug4j fill it, and imports it with Arrow Java's importer.
 */
final class ArrowStreams {

  private ArrowStreams() {}

  /**
   * Takes the next batch of {@code producer} as {@code get_next} would and releases it at once, as
   * a consumer that drops each array; whether there was one.
   */
  static boolean produce(ResultStream producer) {
    ArrowCData.Batch batch = producer.next();
    if (batch == null) {
      return false;
    }
    batch.released().run();
    return true;
  }

  /** {@code field} as Arrow Java reads it through the C Data Interface. */
  static Field arrowField(ArrowCData.Schema field) {
    try (BufferAllocator allocator = new RootAllocator();
        ArrowSchema schema = ArrowSchema.allocateNew(allocator)) {
      ArrowCData.exportSchema(field, schema.memoryAddress());
      return Data.importField(allocator, schema, null);
    }
  }

  /** The fields of {@code schema}, a {@code +s} of columns, as Arrow Java reads them. */
  static List<Field> arrowFields(ArrowCData.Schema schema) {
    return arrowField(schema).getChildren();
  }

  /**
   * Exports {@code producer} into a fresh stream struct of {@code allocator}, commits the export,
   * and imports it with Arrow Java's importer.
   */
  static ArrowReader reader(ResultStream producer, BufferAllocator allocator) {
    try (ArrowArrayStream stream = ArrowArrayStream.allocateNew(allocator)) {
      ArrowCData.exportStream(producer, ArrowCData.streamStruct(stream.memoryAddress()));
      producer.export().commit();
      return Data.importArrayStream(allocator, stream);
    }
  }

  /**
   * Exports through {@code export} into a fresh stream struct and reads every batch of a session
   * table back into a {@link ClientTable}. The consumer allocator must be empty afterwards, so
   * every imported structure was released.
   */
  static ClientTable table(LongConsumer export) {
    try (BufferAllocator allocator = new RootAllocator();
        ArrowArrayStream stream = ArrowArrayStream.allocateNew(allocator)) {
      export.accept(stream.memoryAddress());
      try (ArrowReader reader = Data.importArrayStream(allocator, stream)) {
        VectorSchemaRoot root = reader.getVectorSchemaRoot();
        List<List<Object>> cells = new ArrayList<>();
        for (int c = 0; c < root.getFieldVectors().size(); c++) {
          cells.add(new ArrayList<>());
        }
        while (reader.loadNextBatch()) {
          for (int c = 0; c < root.getFieldVectors().size(); c++) {
            FieldVector vector = root.getVector(c);
            for (int row = 0; row < root.getRowCount(); row++) {
              cells.get(c).add(vector.isNull(row) ? null : value(vector, row));
            }
          }
        }
        List<ClientTable.Column> columns = new ArrayList<>();
        for (int c = 0; c < root.getFieldVectors().size(); c++) {
          columns.add(column(root.getVector(c), cells.get(c)));
        }
        return new ClientTable(columns);
      } catch (IOException failure) {
        throw new UncheckedIOException(failure);
      }
    }
  }

  private static Object value(FieldVector vector, int row) {
    return switch (vector) {
      case LargeVarCharVector strings -> new String(strings.get(row), StandardCharsets.UTF_8);
      case BigIntVector longs -> longs.get(row);
      case BitVector bits -> bits.get(row) == 1;
      default -> throw new IllegalStateException("unexpected session column " + vector);
    };
  }

  private static ClientTable.Column column(FieldVector vector, List<Object> cells) {
    String name = vector.getName();
    return switch (vector) {
      case LargeVarCharVector _ -> ClientTable.Column.strings(name, cells.toArray(String[]::new));
      case BigIntVector _ -> {
        long[] values = new long[cells.size()];
        for (int i = 0; i < values.length; i++) {
          values[i] = (Long) cells.get(i);
        }
        yield ClientTable.Column.int64s(name, values);
      }
      case BitVector _ -> {
        boolean[] values = new boolean[cells.size()];
        for (int i = 0; i < values.length; i++) {
          values[i] = (Boolean) cells.get(i);
        }
        yield ClientTable.Column.bools(name, values);
      }
      default -> throw new IllegalStateException("unexpected session column " + vector);
    };
  }
}
