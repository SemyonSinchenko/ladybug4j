package io.github.semyonsinchenko.ladybug4j.main.client;

import io.github.semyonsinchenko.ladybug4j.common.memory.BufferLease;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryManager;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryOwner;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.PublicationRetain;
import io.github.semyonsinchenko.ladybug4j.common.vector.ScratchBuffers;
import io.github.semyonsinchenko.ladybug4j.processor.CollectedTable.PublishedBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import org.apache.arrow.memory.ArrowBuf;
import org.apache.arrow.memory.BufferAllocator;

/**
 * The lifetime of one Arrow stream export: its source (a query result, or none for a session
 * table), the publication retains its views cover, and the export's own buffers, governor, and
 * scope.
 *
 * <p>A count of live tokens decides when everything closes: one for the stream, one per live view,
 * and one held by the exporting thread until {@link #commit} or {@link #abandon}. The thread that
 * drops the last token closes, in order, the leases of the export's own buffers, the publication
 * retains, the export's scope and governor, and then the source, unless the export was abandoned
 * before it took ownership of the source. That thread may be an Arrow release callback on any
 * thread, so the close never waits on a lock held across execution or I/O, never calls back into
 * the consumer, and never throws: a failure is counted as a release failure of the database's
 * memory budget and logged once.
 *
 * <p>Threading: {@link #view} runs on the thread producing batches; token releases and {@link
 * #cancel} come from any thread.
 */
final class ExportedResult {

  private static final System.Logger LOGGER = System.getLogger(ExportedResult.class.getName());

  private final MemoryManager memory;
  private final AutoCloseable source;
  private final MemoryGovernor governor;
  private final MemoryScope scope;
  private final BufferAllocator allocator;
  private final List<PublicationRetain> retains = new ArrayList<>();
  private final List<BufferLease> leases = new ArrayList<>();
  private final AtomicLong tokens = new AtomicLong(2);
  private final AtomicBoolean streamReleased = new AtomicBoolean();
  private final AtomicBoolean failureLogged = new AtomicBoolean();
  private final Runnable releaseToken = this::releaseToken;

  /** Written before the exporting thread drops its token, so the closing thread observes it. */
  private volatile boolean ownsSource;

  private volatile boolean cancelled;
  private volatile boolean closed;

  /**
   * An export of {@code source}, or of nothing to close when it is {@code null}, whose own bytes
   * are reserved by {@code governor} into owners of {@code scope}; the export owns the governor and
   * the scope from now on.
   */
  ExportedResult(
      MemoryManager memory,
      AutoCloseable source,
      MemoryGovernor governor,
      MemoryScope scope,
      BufferAllocator allocator) {
    this.memory = memory;
    this.source = source;
    this.governor = governor;
    this.scope = scope;
    this.allocator = allocator;
  }

  /** Adds publication retains that the export closes at its last release; before export only. */
  void addRetains(List<PublicationRetain> published) {
    retains.addAll(published);
  }

  /**
   * A zeroed buffer of {@code bytes} owned by the export, readable through the returned segment and
   * exportable through the returned retain until the export closes; before export only.
   *
   * @throws io.github.semyonsinchenko.ladybug4j.common.memory.MemoryLimitExceededException if the
   *     export's governor denies the bytes
   */
  PublishedBuffer allocate(long bytes) {
    MemoryOwner owner = ScratchBuffers.allocate(bytes, governor, scope);
    BufferLease lease;
    try {
      lease = owner.lease();
    } catch (RuntimeException | Error failure) {
      owner.close();
      throw failure;
    }
    leases.add(lease);
    PublicationRetain retain = owner.retainForPublication();
    retains.add(retain);
    return new PublishedBuffer(retain, lease.segment());
  }

  /** The governor of the export's own bytes. */
  MemoryGovernor governor() {
    return governor;
  }

  /** The scope of the export's own owners. */
  MemoryScope scope() {
    return scope;
  }

  /** The metrics of the export's own allocations and copies. */
  MemoryMetrics metrics() {
    return governor.metrics();
  }

  /** The retains the export holds; for tests in this package. */
  List<PublicationRetain> retains() {
    return List.copyOf(retains);
  }

  /** Whether every token was released and everything closed; for tests in this package. */
  boolean isClosed() {
    return closed;
  }

  /**
   * A view of {@code [offset, offset + length)} of {@code retain}'s buffer that holds one token
   * until its last Arrow reference drops.
   */
  ArrowBuf view(PublicationRetain retain, long offset, long length) {
    tokens.incrementAndGet();
    try {
      return retain.exportView(allocator, offset, length, releaseToken);
    } catch (RuntimeException | Error failure) {
      // exportView never runs onRelease when it throws.
      releaseToken();
      throw failure;
    }
  }

  /** Makes the next batch request fail with the cancellation diagnostic; never waits. */
  void cancel() {
    cancelled = true;
  }

  boolean cancelled() {
    return cancelled;
  }

  /** Releases the stream's token; idempotent, called when the stream's reader closes. */
  void streamReleased() {
    if (streamReleased.compareAndSet(false, true)) {
      releaseToken();
    }
  }

  /**
   * The export succeeded: its copies are reported in the database memory status, it owns the source
   * from now on, and the exporting thread lets go. An abandoned export reports no copies.
   */
  void commit() {
    memory.recordExportCopies(metrics().snapshot());
    ownsSource = true;
    releaseToken();
  }

  /**
   * The export failed before the consumer received the stream: everything the export allocated
   * closes, and the source closes too only when {@code closeSource}, because it otherwise stays
   * with its caller.
   */
  void abandon(boolean closeSource) {
    ownsSource = closeSource;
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
      try {
        lease.close();
      } catch (RuntimeException | Error failure) {
        recordFailure(failure);
      }
    }
    for (PublicationRetain retain : retains) {
      try {
        retain.close();
      } catch (RuntimeException | Error failure) {
        recordFailure(failure);
      }
    }
    try {
      scope.close();
    } catch (RuntimeException | Error failure) {
      recordFailure(failure);
    }
    try {
      governor.close();
    } catch (RuntimeException | Error failure) {
      recordFailure(failure);
    }
    if (ownsSource && source != null) {
      try {
        source.close();
      } catch (Exception | Error failure) {
        recordFailure(failure);
      }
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
}
