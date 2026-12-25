package io.github.semyonsinchenko.ladybug4j.testplugins;

import io.github.semyonsinchenko.ladybug4j.storage.spi.ByteSource;
import io.github.semyonsinchenko.ladybug4j.storage.spi.ByteSourceProvider;
import io.github.semyonsinchenko.ladybug4j.storage.spi.SourceVersion;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.NoSuchFileException;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * A test byte source of scheme {@code mem}: objects are byte arrays put by location, each with a
 * version that {@link #touch} advances, as a blob store's object version changes when the object is
 * replaced. Counts opens, closes and reads.
 */
public final class MemoryByteSources implements ByteSourceProvider {

  private record StoredObject(byte[] bytes, long version) {}

  private final Map<String, StoredObject> objects = new ConcurrentHashMap<>();
  private final AtomicInteger opened = new AtomicInteger();
  private final AtomicInteger closed = new AtomicInteger();
  private final AtomicLong reads = new AtomicLong();

  /** Stores {@code bytes} at {@code location}, version 1. */
  public MemoryByteSources put(String location, byte[] bytes) {
    objects.put(location, new StoredObject(bytes, 1));
    return this;
  }

  /** Replaces the object at {@code location} by the same bytes under the next version. */
  public void touch(String location) {
    objects.computeIfPresent(
        location, (name, stored) -> new StoredObject(stored.bytes(), stored.version() + 1));
  }

  @Override
  public String scheme() {
    return "mem";
  }

  @Override
  public SourceVersion version(String location) throws IOException {
    StoredObject stored = find(location);
    // Modified at the epoch, so an open never waits out a racy window.
    return new SourceVersion(stored.version(), stored.bytes().length, 0);
  }

  @Override
  public boolean exists(String location) {
    return objects.containsKey(location);
  }

  @Override
  public ByteSource open(String location) throws IOException {
    byte[] bytes = find(location).bytes();
    opened.incrementAndGet();
    return new ByteSource() {
      private boolean sourceClosed;

      @Override
      public long sizeBytes() {
        return bytes.length;
      }

      @Override
      public long read(ByteBuffer dest, long offset) throws IOException {
        int length = available(offset, dest.remaining());
        dest.put(dest.position(), bytes, (int) offset, length);
        return length;
      }

      @Override
      public long read(byte[] dest, int destOffset, int length, long offset) throws IOException {
        int available = available(offset, length);
        System.arraycopy(bytes, (int) offset, dest, destOffset, available);
        return available;
      }

      private int available(long offset, int length) throws IOException {
        if (sourceClosed) {
          throw new IOException("closed");
        }
        reads.incrementAndGet();
        return (int) Math.max(0, Math.min(length, bytes.length - offset));
      }

      @Override
      public void close() {
        if (!sourceClosed) {
          sourceClosed = true;
          closed.incrementAndGet();
        }
      }
    };
  }

  private StoredObject find(String location) throws NoSuchFileException {
    StoredObject stored = objects.get(location);
    if (stored == null) {
      throw new NoSuchFileException(location);
    }
    return stored;
  }

  /** Sources opened so far. */
  public int opened() {
    return opened.get();
  }

  /** Sources closed so far. */
  public int closed() {
    return closed.get();
  }

  /** Reads made so far. */
  public long reads() {
    return reads.get();
  }
}
