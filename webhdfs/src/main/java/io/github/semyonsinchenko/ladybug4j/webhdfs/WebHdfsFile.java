package io.github.semyonsinchenko.ladybug4j.webhdfs;

import io.github.semyonsinchenko.ladybug4j.storage.spi.ByteSource;
import java.io.IOException;
import java.nio.ByteBuffer;

/**
 * One opened WebHDFS file: its length as {@code GETFILESTATUS} reported it at open, read with
 * ranged {@code OPEN} requests. Holds no connection or buffer; closing only rejects later reads.
 */
final class WebHdfsFile implements ByteSource {

  private final WebHdfsByteSources provider;
  private final String location;
  private final long sizeBytes;
  private volatile boolean closed;

  WebHdfsFile(WebHdfsByteSources provider, String location, long sizeBytes) {
    this.provider = provider;
    this.location = location;
    this.sizeBytes = sizeBytes;
  }

  @Override
  public long sizeBytes() {
    return sizeBytes;
  }

  @Override
  public long read(ByteBuffer dest, long offset) throws IOException {
    requireOpen();
    return provider.readRange(location, sizeBytes, dest.duplicate(), offset);
  }

  @Override
  public long read(byte[] dest, int destOffset, int length, long offset) throws IOException {
    requireOpen();
    return provider.readRange(
        location, sizeBytes, ByteBuffer.wrap(dest, destOffset, length), offset);
  }

  private void requireOpen() throws IOException {
    if (closed) {
      throw new IOException(location + " is closed");
    }
  }

  @Override
  public void close() {
    closed = true;
  }
}
