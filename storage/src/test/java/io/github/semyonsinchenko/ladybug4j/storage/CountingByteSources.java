package io.github.semyonsinchenko.ladybug4j.storage;

import io.github.semyonsinchenko.ladybug4j.storage.spi.ByteSource;
import io.github.semyonsinchenko.ladybug4j.storage.spi.ByteSourceProvider;
import io.github.semyonsinchenko.ladybug4j.storage.spi.SourceVersion;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Local files behind a counting byte source: the number of read requests and of opened and closed
 * sources, so a test can show how many round trips a reader would pay on a remote source.
 */
public final class CountingByteSources implements ByteSourceProvider {

  private final AtomicInteger reads = new AtomicInteger();
  private final AtomicInteger opened = new AtomicInteger();
  private final AtomicInteger closed = new AtomicInteger();

  /** Read requests since construction or the last {@link #resetReads()}. */
  public int reads() {
    return reads.get();
  }

  public void resetReads() {
    reads.set(0);
  }

  public int opened() {
    return opened.get();
  }

  public int closed() {
    return closed.get();
  }

  @Override
  public String scheme() {
    return LocalFiles.SCHEME;
  }

  @Override
  public SourceVersion version(String location) throws IOException {
    return LocalFiles.INSTANCE.version(location);
  }

  @Override
  public boolean exists(String location) throws IOException {
    return LocalFiles.INSTANCE.exists(location);
  }

  @Override
  public ByteSource open(String location) throws IOException {
    ByteSource local = LocalFiles.INSTANCE.open(location);
    opened.incrementAndGet();
    return new ByteSource() {
      @Override
      public long sizeBytes() {
        return local.sizeBytes();
      }

      @Override
      public long read(ByteBuffer dest, long offset) throws IOException {
        reads.incrementAndGet();
        return local.read(dest, offset);
      }

      @Override
      public long read(byte[] dest, int destOffset, int length, long offset) throws IOException {
        reads.incrementAndGet();
        return local.read(dest, destOffset, length, offset);
      }

      @Override
      public void close() throws IOException {
        closed.incrementAndGet();
        local.close();
      }
    };
  }
}
