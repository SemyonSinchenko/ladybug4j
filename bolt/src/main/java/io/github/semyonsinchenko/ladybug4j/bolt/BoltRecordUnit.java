package io.github.semyonsinchenko.ladybug4j.bolt;

import io.github.semyonsinchenko.ladybug4j.processor.spi.ResultLease;
import io.github.semyonsinchenko.ladybug4j.processor.spi.ResultUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * One unit of the {@code bolt} format: framed {@code RECORD} messages and the end offset of each.
 *
 * <p>Ownership: the consumer's until {@link #close()}, which returns the lease; reads after close
 * fail.
 */
final class BoltRecordUnit implements ResultUnit {

  private final byte[] bytes;
  private final int[] ends;
  private final ResultLease lease;
  private final AtomicBoolean closed = new AtomicBoolean();

  BoltRecordUnit(byte[] bytes, int[] ends, ResultLease lease) {
    this.bytes = bytes;
    this.ends = ends;
    this.lease = lease;
  }

  @Override
  public int rowCount() {
    return ends.length;
  }

  /** The framed bytes; records {@code [from, to)} span {@code [start(from), end(to - 1))}. */
  byte[] bytes() {
    requireOpen();
    return bytes;
  }

  /** The offset where record {@code record} starts. */
  int start(int record) {
    return record == 0 ? 0 : ends[record - 1];
  }

  /** The offset after record {@code record}. */
  int end(int record) {
    return ends[record];
  }

  private void requireOpen() {
    if (closed.get()) {
      throw new IllegalStateException("Bolt unit is closed");
    }
  }

  @Override
  public void close() {
    if (closed.compareAndSet(false, true)) {
      lease.close();
    }
  }
}
