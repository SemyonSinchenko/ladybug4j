package io.github.semyonsinchenko.ladybug4j.s3;

import io.github.semyonsinchenko.ladybug4j.storage.spi.ByteSource;
import java.io.IOException;
import java.net.URI;
import java.nio.ByteBuffer;

/**
 * One opened S3 object: its size and entity tag as {@code HEAD} reported them at open, read with
 * ranged {@code GET}s pinned to that tag. Holds no connection or buffer; closing only rejects later
 * reads.
 */
final class S3Object implements ByteSource {

  private final S3ByteSources provider;
  private final String location;
  private final URI uri;
  private final String etag;
  private final long sizeBytes;
  private volatile boolean closed;

  S3Object(S3ByteSources provider, String location, URI uri, String etag, long sizeBytes) {
    this.provider = provider;
    this.location = location;
    this.uri = uri;
    this.etag = etag;
    this.sizeBytes = sizeBytes;
  }

  @Override
  public long sizeBytes() {
    return sizeBytes;
  }

  @Override
  public long read(ByteBuffer dest, long offset) throws IOException {
    requireOpen();
    return provider.readRange(location, uri, etag, sizeBytes, dest.duplicate(), offset);
  }

  @Override
  public long read(byte[] dest, int destOffset, int length, long offset) throws IOException {
    requireOpen();
    return provider.readRange(
        location, uri, etag, sizeBytes, ByteBuffer.wrap(dest, destOffset, length), offset);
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
