package io.github.semyonsinchenko.ladybug4j.main.client;

import io.github.semyonsinchenko.ladybug4j.common.memory.BufferLease;
import io.github.semyonsinchenko.ladybug4j.common.memory.CopyReason;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryManager;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryOwner;
import io.github.semyonsinchenko.ladybug4j.common.memory.PublicationRetain;
import io.github.semyonsinchenko.ladybug4j.common.vector.ScratchBuffers;
import io.github.semyonsinchenko.ladybug4j.processor.result.ResultBatch.PublishedBuffer;
import io.github.semyonsinchenko.ladybug4j.processor.result.ResultHolder;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.apache.arrow.memory.ArrowBuf;
import org.apache.arrow.memory.BufferAllocator;

/**
 * The lifetime of one Arrow stream export: its batch source (a query's live result, or a fixed
 * session table), the {@link ResultHolder} whose bytes its batches use, and the buffers it owns.
 *
 * <p>Tokens decide when things close. The export holds one token of the holder until it closes. It
 * closes when its own count drops to zero: one token for the stream, one per live {@link Batch},
 * and one held by the exporting thread until {@link #commit} or {@link #abandon}. A batch is one
 * exported Arrow array: it holds the publication retains of its result batch and the buffers the
 * export allocated for it, such as a packed Boolean bitmap, and one token per live view; its last
 * view's release closes them, whatever the stream does. Under a result-stream region that marks the
 * array's slices closed; their bytes return when their region epoch closes (at the retention cap,
 * or when the holder's last token goes). Releasing the stream lets go of the source: a running
 * query is cancelled without waiting, and its untaken batches are released.
 *
 * <p>The thread that drops a last token may be an Arrow release callback on any thread, so closing
 * never waits on a lock held across execution or I/O, never calls back into the consumer, and never
 * throws: a failure is counted as a release failure of the database's memory budget and logged
 * once.
 *
 * <p>Threading: {@link #begin} and {@link Batch#view} run on the thread producing batches; token
 * releases come from any thread.
 */
final class ExportedResult {

  private static final System.Logger LOGGER = System.getLogger(ExportedResult.class.getName());

  private final MemoryManager memory;
  private final BatchSource source;
  private final ResultHolder holder;
  private final BufferAllocator allocator;
  private final AtomicLong tokens = new AtomicLong(2);
  private final AtomicBoolean streamReleased = new AtomicBoolean();
  private final AtomicBoolean sourceReleased = new AtomicBoolean();
  private final AtomicBoolean failureLogged = new AtomicBoolean();
  private final Runnable releaseToken = this::releaseToken;
  private final List<MemoryOwner> owners = new ArrayList<>();
  private final List<BufferLease> leases = new ArrayList<>();
  private final List<PublicationRetain> retains = new ArrayList<>();
  private PublishedBuffer childValidity;
  private long childValidityBits;

  /** Written before the exporting thread drops its token, so the releasing thread observes it. */
  private volatile boolean ownsSource;

  private volatile boolean committed;
  private volatile boolean closed;

  /**
   * An export of {@code source} whose bytes {@code holder} reserves; the export holds one holder
   * token, which the caller took for it, until it closes.
   */
  ExportedResult(
      MemoryManager memory, BatchSource source, ResultHolder holder, BufferAllocator allocator) {
    this.memory = memory;
    this.source = source;
    this.holder = holder;
    this.allocator = allocator;
  }

  /** The holder whose governor reserves the export's bytes. */
  ResultHolder holder() {
    return holder;
  }

  /**
   * A zeroed buffer of {@code bytes} that the export owns until it closes, readable through the
   * returned segment and exportable through the returned retain; for session tables and the shared
   * internal-ID child bitmap.
   *
   * @throws io.github.semyonsinchenko.ladybug4j.common.memory.MemoryLimitExceededException if the
   *     holder's governor denies the bytes
   */
  PublishedBuffer allocate(long bytes) {
    ScratchBuffers.Allocation scratch =
        ScratchBuffers.allocate(bytes, holder.governor(), holder.scope());
    MemoryOwner owner = scratch.owner();
    owners.add(owner);
    BufferLease lease = scratch.lease();
    leases.add(lease);
    PublicationRetain retain = owner.retainForPublication();
    retains.add(retain);
    return new PublishedBuffer(retain, lease.segment(), 0);
  }

  /**
   * An all-valid bitmap of at least {@code bits} bits that every internal-ID child of every batch
   * views: allocated by the first call, at the first batch's size rounded up to a power of two, and
   * replaced by a larger one only for a larger batch.
   */
  PublishedBuffer childValidity(long bits) {
    if (childValidity == null || childValidityBits < bits) {
      long size = Math.max(64, Long.highestOneBit(Math.max(1, bits - 1)) << 1);
      childValidity = allocate(ArrowExport.bitmapBytes(size));
      ArrowExport.setValid(childValidity.segment(), size);
      childValidityBits = size;
    }
    return childValidity;
  }

  /** The retains the export itself holds; for tests in this package. */
  List<PublicationRetain> retains() {
    return List.copyOf(retains);
  }

  /** Whether every token was released and everything closed; for tests in this package. */
  boolean isClosed() {
    return closed;
  }

  /** The source of the export's batches. */
  BatchSource source() {
    return source;
  }

  /** Starts the next exported array; it holds one export token until its last view is released. */
  Batch begin() {
    tokens.incrementAndGet();
    ArrowExport.liveExportStarted();
    return new Batch();
  }

  /**
   * Releases the stream's token and, once the export owns it, lets go of the source; idempotent.
   */
  void streamReleased() {
    if (streamReleased.compareAndSet(false, true)) {
      if (ownsSource) {
        releaseSource();
      }
      if (committed) {
        ArrowExport.liveExportEnded();
      }
      releaseToken();
    }
  }

  private void releaseSource() {
    if (sourceReleased.compareAndSet(false, true)) {
      try {
        source.release();
      } catch (RuntimeException | Error failure) {
        recordFailure(failure);
      }
    }
  }

  /**
   * The consumer received the stream: it is counted as a live export, the export owns the source
   * from now on, and the exporting thread lets go.
   */
  void commit() {
    ownsSource = true;
    committed = true;
    ArrowExport.liveExportStarted();
    releaseToken();
  }

  /**
   * The export failed before the consumer received the stream: everything the export allocated
   * closes, and the source is released too only when {@code releaseSource}, because it otherwise
   * stays with its caller. No copy is reported.
   */
  void abandon(boolean releaseSource) {
    if (releaseSource) {
      ownsSource = true;
      releaseSource();
    }
    streamReleased();
    releaseToken();
  }

  private void releaseToken() {
    long left = tokens.decrementAndGet();
    if (left == 0) {
      closeAll();
    } else if (left < 0) {
      recordFailure(new IllegalStateException("export token released more often than taken"));
    }
  }

  private void closeAll() {
    closed = true;
    for (BufferLease lease : leases) {
      closeRecording(lease);
    }
    for (PublicationRetain retain : retains) {
      try {
        retain.close();
      } catch (RuntimeException | Error failure) {
        recordFailure(failure);
      }
    }
    for (MemoryOwner owner : owners) {
      closeRecording(owner);
    }
    try {
      holder.release();
    } catch (RuntimeException | Error failure) {
      recordFailure(failure);
    }
  }

  private void closeRecording(AutoCloseable closeable) {
    try {
      closeable.close();
    } catch (Exception | Error failure) {
      recordFailure(failure);
    }
  }

  private void recordFailure(Throwable failure) {
    if (failure instanceof VirtualMachineError error) {
      throw error;
    }
    memory.recordReleaseFailure();
    if (failureLogged.compareAndSet(false, true)) {
      LOGGER.log(System.Logger.Level.WARNING, "releasing an Arrow export failed", failure);
    }
  }

  /**
   * One exported array: the publication retains of its result batch, the buffers allocated for it,
   * and one token per live view plus one held while it is built. Its last token closes them and
   * releases its export token.
   */
  final class Batch {

    private final AtomicInteger viewTokens = new AtomicInteger(1);
    private final List<PublicationRetain> batchRetains = new ArrayList<>();
    private final List<MemoryOwner> batchOwners = new ArrayList<>(2);
    private final List<BufferLease> batchLeases = new ArrayList<>(2);
    private final Runnable releaseView = this::releaseView;
    private long intervalNanosBytes;
    private long uuidBytes;

    /** The export's shared all-valid internal-ID child bitmap of at least {@code bits} bits. */
    PublishedBuffer childValidity(long bits) {
      return ExportedResult.this.childValidity(bits);
    }

    /** Takes over {@code published}, closing each retain when this array's last view drops. */
    void addRetains(List<PublicationRetain> published) {
      batchRetains.addAll(published);
    }

    /**
     * A zeroed buffer of {@code bytes} for this array only, such as a packed Boolean bitmap.
     *
     * @throws io.github.semyonsinchenko.ladybug4j.common.memory.MemoryLimitExceededException if the
     *     holder's governor denies the bytes
     */
    PublishedBuffer allocate(long bytes) {
      ScratchBuffers.Allocation scratch =
          ScratchBuffers.allocate(bytes, holder.governor(), holder.scope());
      MemoryOwner owner = scratch.owner();
      batchOwners.add(owner);
      BufferLease lease = scratch.lease();
      batchLeases.add(lease);
      PublicationRetain retain = owner.retainForPublication();
      batchRetains.add(retain);
      return new PublishedBuffer(retain, lease.segment(), 0);
    }

    /**
     * Records {@code bytes} of query-result data copied for this array as an interop copy, in the
     * holder's metrics and the database memory status, as the array is handed out.
     */
    void recordInteropCopy(long bytes) {
      holder.governor().metrics().recordCopy(CopyReason.INTEROP, bytes);
      memory.recordExportCopies(bytes, bytes);
    }

    /**
     * Records {@code bytes} of {@code decimal128} values written for this array from narrower
     * decimal values, in the holder's metrics and the database memory status's copied bytes, as the
     * array is handed out.
     */
    void recordDecimalWideningCopy(long bytes) {
      holder.governor().metrics().recordCopy(CopyReason.DECIMAL_WIDENING, bytes);
      memory.recordExportCopies(0, bytes);
    }

    /** Notes {@code bytes} of {@code month_day_nano} values converted for this array. */
    void addIntervalNanosCopy(long bytes) {
      intervalNanosBytes += bytes;
    }

    /**
     * Records the noted {@code month_day_nano} bytes once, in the holder's metrics and the database
     * memory status's copied bytes, when the whole array converted and is handed out.
     */
    void recordIntervalNanosCopy() {
      if (intervalNanosBytes > 0) {
        holder.governor().metrics().recordCopy(CopyReason.INTERVAL_NANOS, intervalNanosBytes);
        memory.recordExportCopies(0, intervalNanosBytes);
        intervalNanosBytes = 0;
      }
      if (uuidBytes > 0) {
        holder.governor().metrics().recordCopy(CopyReason.UUID_BYTES, uuidBytes);
        memory.recordExportCopies(0, uuidBytes);
        uuidBytes = 0;
      }
    }

    /** Notes {@code bytes} of {@code arrow.uuid} values converted for this array. */
    void addUuidCopy(long bytes) {
      uuidBytes += bytes;
    }

    /**
     * A view of {@code [offset, offset + length)} of {@code retain}'s buffer that holds one token
     * of this array until its last Arrow reference drops.
     */
    ArrowBuf view(PublicationRetain retain, long offset, long length) {
      viewTokens.incrementAndGet();
      try {
        return retain.exportView(allocator, offset, length, releaseView);
      } catch (RuntimeException | Error failure) {
        // exportView never runs onRelease when it throws.
        releaseView();
        throw failure;
      }
    }

    /** The array was built, or its build failed: its views alone keep it alive from now on. */
    void built() {
      releaseView();
    }

    private void releaseView() {
      int left = viewTokens.decrementAndGet();
      if (left > 0) {
        return;
      }
      if (left < 0) {
        recordFailure(new IllegalStateException("view token released more often than taken"));
        return;
      }
      for (BufferLease lease : batchLeases) {
        closeRecording(lease);
      }
      for (PublicationRetain retain : batchRetains) {
        try {
          retain.close();
        } catch (RuntimeException | Error failure) {
          recordFailure(failure);
        }
      }
      for (MemoryOwner owner : batchOwners) {
        closeRecording(owner);
      }
      ArrowExport.liveExportEnded();
      releaseToken();
    }
  }
}
