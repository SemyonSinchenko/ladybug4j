package io.github.semyonsinchenko.ladybug4j.main.smoke;

import java.lang.foreign.AddressLayout;
import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.function.LongConsumer;

/**
 * A minimal Arrow C stream consumer in plain FFM, so the fat-jar smoke reads results the way a
 * foreign consumer does, without any Arrow library. It reads a {@code +s} root whose columns are
 * {@code l} (int64) or {@code U} (large UTF-8); the smoke queries return nothing else.
 */
final class CStreams {

  private static final long STREAM_BYTES = 40;
  private static final long SCHEMA_BYTES = 72;
  private static final long ARRAY_BYTES = 80;
  private static final AddressLayout POINTER = ValueLayout.ADDRESS;
  private static final ValueLayout.OfLong INT64 = ValueLayout.JAVA_LONG_UNALIGNED;
  private static final Linker LINKER = Linker.nativeLinker();
  private static final FunctionDescriptor GET =
      FunctionDescriptor.of(ValueLayout.JAVA_INT, POINTER, POINTER);
  private static final FunctionDescriptor ERROR = FunctionDescriptor.of(POINTER, POINTER);
  private static final FunctionDescriptor RELEASE = FunctionDescriptor.ofVoid(POINTER);

  private CStreams() {}

  /** One imported stream; {@link #close()} releases the current array and the stream. */
  static final class Reader implements AutoCloseable {

    private final Arena arena = Arena.ofConfined();
    private final MemorySegment stream = arena.allocate(STREAM_BYTES, 8);
    private final MemorySegment array = arena.allocate(ARRAY_BYTES, 8);
    private final List<String> names = new ArrayList<>();
    private boolean arrayLive;
    private boolean streamLive;

    private Reader() {}

    /** Calls {@code exporter} with the address of a zeroed stream struct, then reads the schema. */
    static Reader open(LongConsumer exporter) throws Throwable {
      Reader reader = new Reader();
      try {
        exporter.accept(reader.stream.address());
        reader.streamLive = true;
        reader.readSchema();
        return reader;
      } catch (Throwable failure) {
        reader.close();
        throw failure;
      }
    }

    List<String> names() {
      return names;
    }

    /** Loads the next batch; false at the end of the stream. */
    boolean next() throws Throwable {
      releaseArray();
      int code = (int) call(stream.get(POINTER, 8), GET).invokeExact(stream, array);
      if (code != 0) {
        MemorySegment text =
            (MemorySegment) call(stream.get(POINTER, 16), ERROR).invokeExact(stream);
        throw new IllegalStateException(
            "get_next failed with "
                + code
                + ": "
                + (text.equals(MemorySegment.NULL)
                    ? "no message"
                    : text.reinterpret(Long.MAX_VALUE).getString(0)));
      }
      if (array.get(POINTER, 64).equals(MemorySegment.NULL)) {
        return false;
      }
      arrayLive = true;
      if (array.get(INT64, 16) != 0) {
        throw new IllegalStateException("a root array with an offset is not supported");
      }
      return true;
    }

    long rows() {
      return array.get(INT64, 0);
    }

    long int64(int column, long row) {
      MemorySegment child = child(column);
      long index = child.get(INT64, 16) + row;
      return buffer(child, 1, (index + 1) * 8).get(INT64, index * 8);
    }

    String largeUtf8(int column, long row) {
      MemorySegment child = child(column);
      long index = child.get(INT64, 16) + row;
      MemorySegment offsets = buffer(child, 1, (index + 2) * 8);
      long start = offsets.get(INT64, index * 8);
      long end = offsets.get(INT64, (index + 1) * 8);
      byte[] bytes =
          buffer(child, 2, end).asSlice(start, end - start).toArray(ValueLayout.JAVA_BYTE);
      return new String(bytes, StandardCharsets.UTF_8);
    }

    boolean valid(int column, long row) {
      MemorySegment child = child(column);
      MemorySegment buffers = child.get(POINTER, 40).reinterpret(8);
      if (buffers.get(POINTER, 0).equals(MemorySegment.NULL)) {
        return true;
      }
      long index = child.get(INT64, 16) + row;
      byte bits = buffer(child, 0, index / 8 + 1).get(ValueLayout.JAVA_BYTE, index / 8);
      return (bits >> (index % 8) & 1) != 0;
    }

    @Override
    public void close() {
      try {
        releaseArray();
        if (streamLive) {
          streamLive = false;
          call(stream.get(POINTER, 24), RELEASE).invokeExact(stream);
        }
      } catch (Throwable failure) {
        throw new IllegalStateException(failure);
      } finally {
        arena.close();
      }
    }

    private void readSchema() throws Throwable {
      MemorySegment schema = arena.allocate(SCHEMA_BYTES, 8);
      int code = (int) call(stream.get(POINTER, 0), GET).invokeExact(stream, schema);
      if (code != 0) {
        throw new IllegalStateException("get_schema failed with " + code);
      }
      try {
        long count = schema.get(INT64, 32);
        MemorySegment children = schema.get(POINTER, 40).reinterpret(count * 8);
        for (long i = 0; i < count; i++) {
          MemorySegment child = children.get(POINTER, i * 8).reinterpret(SCHEMA_BYTES);
          names.add(child.get(POINTER, 8).reinterpret(Long.MAX_VALUE).getString(0));
        }
      } finally {
        call(schema.get(POINTER, 56), RELEASE).invokeExact(schema);
      }
    }

    private MemorySegment child(int column) {
      long count = array.get(INT64, 32);
      if (column < 0 || column >= count) {
        throw new IndexOutOfBoundsException("column " + column + " of " + count);
      }
      return array
          .get(POINTER, 48)
          .reinterpret(count * 8)
          .get(POINTER, column * 8L)
          .reinterpret(ARRAY_BYTES);
    }

    private static MemorySegment buffer(MemorySegment child, int index, long bytes) {
      long count = child.get(INT64, 24);
      if (index >= count) {
        throw new IndexOutOfBoundsException("buffer " + index + " of " + count);
      }
      return child
          .get(POINTER, 40)
          .reinterpret(count * 8)
          .get(POINTER, index * 8L)
          .reinterpret(bytes);
    }

    private void releaseArray() throws Throwable {
      if (arrayLive) {
        arrayLive = false;
        call(array.get(POINTER, 64), RELEASE).invokeExact(array);
      }
    }

    private static MethodHandle call(MemorySegment function, FunctionDescriptor descriptor) {
      return LINKER.downcallHandle(function, descriptor);
    }
  }
}
